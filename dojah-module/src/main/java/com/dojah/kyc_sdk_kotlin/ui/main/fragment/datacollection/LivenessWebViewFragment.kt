package com.dojah.kyc_sdk_kotlin.ui.main.fragment.datacollection

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.content.ContextCompat
import androidx.fragment.app.activityViewModels
import androidx.navigation.navGraphViewModels
import com.dojah.kyc_sdk_kotlin.DojahSdk
import com.dojah.kyc_sdk_kotlin.R
import com.dojah.kyc_sdk_kotlin.core.Result
import com.dojah.kyc_sdk_kotlin.core.util.encrypted
import com.dojah.kyc_sdk_kotlin.databinding.FragmentLivenessWebviewBinding
import com.dojah.kyc_sdk_kotlin.domain.responses.LivenessWidgetResult
import com.dojah.kyc_sdk_kotlin.ui.base.ErrorFragment
import com.dojah.kyc_sdk_kotlin.ui.base.NavigationViewModel
import com.dojah.kyc_sdk_kotlin.ui.main.fragment.Routes
import com.dojah.kyc_sdk_kotlin.ui.main.viewmodel.GovDataViewModel
import com.dojah.kyc_sdk_kotlin.ui.main.viewmodel.VerificationViewModel
import com.dojah.kyc_sdk_kotlin.ui.utils.FailedReasons
import com.dojah.kyc_sdk_kotlin.ui.utils.KycPages
import com.dojah.kyc_sdk_kotlin.ui.utils.delegates.viewBinding
import com.google.gson.JsonSyntaxException
import timber.log.Timber
import java.io.IOException

class LivenessWebViewFragment : ErrorFragment(R.layout.fragment_liveness_webview) {
    private val binding by viewBinding { FragmentLivenessWebviewBinding.bind(it) }

    private val viewModel by navGraphViewModels<VerificationViewModel>(Routes.verification_route) { DojahSdk.dojahContainer.verificationViewModelFactory }
    private val govViewModel by navGraphViewModels<GovDataViewModel>(Routes.verification_route) { DojahSdk.dojahContainer.govViewModelFactory }
    private val navViewModel by activityViewModels<NavigationViewModel> { DojahSdk.dojahContainer.navViewModelFactory }

    private var awaitingCheck = false
    private var remounts = 0
    private var hostedWebView: WebView? = null
    private var fullscreenView: View? = null
    private var fullscreenCallback: WebChromeClient.CustomViewCallback? = null
    private var sandboxVisibility = View.GONE
    private var footerVisibility = View.VISIBLE

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        observeLivenessCheck()
        val webView = binding.livenessWebView
        hostedWebView = webView
        configureWebView(webView)
        attachOverContent(webView)
        webView.post {
            if (!isAdded) return@post
            loadHostPage(webView)
        }
    }

    private fun observeLivenessCheck() {
        govViewModel.submitLivenessLiveData.observe(viewLifecycleOwner) { result ->
            if (!awaitingCheck || result == null) return@observe
            when (result) {
                is Result.Loading -> showLoading()
                is Result.Success -> {
                    awaitingCheck = false
                    dismissLoading()
                    govViewModel.resetDocTypeLiveData()
                    navViewModel.navigateNextStep()
                }
                is Result.Error -> {
                    awaitingCheck = false
                    dismissLoading()
                    govViewModel.resetDocTypeLiveData()
                    navigateToErrorPage(result)
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(webView: WebView) {
        webView.setBackgroundColor(Color.WHITE)
        webView.isVerticalScrollBarEnabled = false
        webView.isHorizontalScrollBarEnabled = false
        webView.overScrollMode = View.OVER_SCROLL_NEVER
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.mediaPlaybackRequiresUserGesture = false
        webView.settings.useWideViewPort = true
        webView.settings.loadWithOverviewMode = false
        webView.settings.setSupportZoom(false)
        webView.settings.builtInZoomControls = false
        webView.settings.displayZoomControls = false
        webView.settings.allowFileAccess = false
        webView.settings.allowContentAccess = false
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                Timber.d(
                    "Liveness navigation url=%s mainFrame=%s host=%s",
                    request.url,
                    request.isForMainFrame,
                    request.url.host,
                )
                if (!request.isForMainFrame) return false
                return request.url.host != LIVENESS_HOST
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                Timber.d("Liveness page started url=%s", url)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                Timber.d("Liveness page finished url=%s", url)
                view.scrollTo(0, 0)
            }
        }
        webView.setOnScrollChangeListener { view, _, _, _, _ ->
            if (view.scrollX != 0 || view.scrollY != 0) view.scrollTo(0, 0)
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                val cameraGranted = ContextCompat.checkSelfPermission(
                    requireContext(),
                    Manifest.permission.CAMERA,
                ) == PackageManager.PERMISSION_GRANTED
                val wantsCamera = request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                val pageUri = webView.url?.let(android.net.Uri::parse)
                val trustedPage = pageUri?.scheme == "https" && pageUri.host == LIVENESS_HOST
                Timber.d(
                    "Liveness web permission origin=%s resources=%s cameraGranted=%s trustedPage=%s",
                    request.origin,
                    request.resources.contentToString(),
                    cameraGranted,
                    trustedPage,
                )
                if (trustedPage && wantsCamera && cameraGranted) {
                    request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
                } else {
                    request.deny()
                }
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (fullscreenView != null) {
                    callback.onCustomViewHidden()
                    return
                }
                fullscreenView = view
                fullscreenCallback = callback
                (activity?.window?.decorView as? FrameLayout)?.addView(
                    view,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
            }

            override fun onHideCustomView() {
                hideFullscreen()
            }
        }
        webView.addJavascriptInterface(
            LivenessJsBridge(
                onComplete = { payload -> requireActivity().runOnUiThread { handleComplete(payload) } },
                onError = { payload -> requireActivity().runOnUiThread { handleError(payload) } },
            ),
            BRIDGE_NAME,
        )
    }

    private fun attachOverContent(webView: WebView) {
        val parent = activity?.findViewById<View>(R.id.root) as? ConstraintLayout ?: return
        hideChrome()
        (webView.parent as? ViewGroup)?.removeView(webView)
        val params = ConstraintLayout.LayoutParams(0, 0).apply {
            topToBottom = R.id.toolbar
            bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
            startToStart = ConstraintLayout.LayoutParams.PARENT_ID
            endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
        }
        val overlay = parent.findViewById<View>(R.id.overlay)
        val index = parent.indexOfChild(overlay).takeIf { it >= 0 } ?: parent.childCount
        parent.addView(webView, index, params)
        webView.post {
            if (!isAdded) return@post
            pinBelowToolbar(webView)
        }
    }

    private fun pinBelowToolbar(webView: WebView) {
        val parent = webView.parent as? ConstraintLayout ?: return
        val toolbar = parent.findViewById<View>(R.id.toolbar) ?: return
        val params = webView.layoutParams as? ConstraintLayout.LayoutParams ?: return
        params.width = 0
        params.height = 0
        params.topToTop = ConstraintLayout.LayoutParams.UNSET
        params.topToBottom = toolbar.id
        params.topMargin = 0
        params.bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
        params.startToStart = ConstraintLayout.LayoutParams.PARENT_ID
        params.endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
        webView.layoutParams = params
        toolbar.bringToFront()
        parent.findViewById<View>(R.id.progress_indicator)?.bringToFront()
        parent.findViewById<View>(R.id.overlay)?.bringToFront()
    }

    private fun hideChrome() {
        val host = activity ?: return
        host.findViewById<View>(R.id.toolbar)?.visibility = View.VISIBLE
        host.findViewById<View>(R.id.sandbox_tag)?.let {
            sandboxVisibility = it.visibility
            it.visibility = View.GONE
        }
        host.findViewById<View>(R.id.footer)?.let {
            footerVisibility = it.visibility
            it.visibility = View.GONE
        }
    }

    private fun restoreChrome() {
        val host = activity ?: return
        host.findViewById<View>(R.id.sandbox_tag)?.visibility = sandboxVisibility
        host.findViewById<View>(R.id.footer)?.visibility = footerVisibility
    }

    private fun loadHostPage(webView: WebView) {
        val html = try {
            requireContext().assets.open(HOST_ASSET).bufferedReader().use { it.readText() }
        } catch (error: IOException) {
            Timber.e(error, "Liveness host page could not be read")
            navigateToErrorPage(FailedReasons.SELFIE_NO_CAPTURE.message)
            return
        }
        val page = html
            .replace("__REFERENCE_ID__", safeReference(govViewModel.livenessReferenceId()))
            .replace("__BRAND_COLOR__", safeBrandColor(viewModel.prefManager.getMaterialButtonBgColor))
        val pageUrl = "https://$LIVENESS_HOST/active_liveness/sdk/host.html"
        webView.loadDataWithBaseURL(
            pageUrl,
            page,
            "text/html",
            "UTF-8",
            pageUrl,
        )
    }

    private fun handleComplete(payload: String) {
        if (!isAdded) return
        val result = parse(payload) ?: return
        Timber.d(
            "Liveness finished session=%s result=%s code=%s",
            result.sessionId,
            result.verdict,
            result.code,
        )
        when (result.verdict) {
            "Real" -> submitFrame(result.baseFrame)
            "Spoof" -> navigateToErrorPage(FailedReasons.SELFIE_NO_CAPTURE.message)
            "Undecided" -> showShortToast(getString(R.string.liveness_needs_review))
            else -> retryOrFail(result.code)
        }
    }

    private fun handleError(payload: String) {
        if (!isAdded) return
        val result = parse(payload)
        Timber.d("Liveness loader failed code=%s", result?.code)
        if (result?.code == "CAMERA_DENIED") {
            showShortToast(getString(R.string.liveness_try_again))
            return
        }
        retryOrFail(result?.code)
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun submitFrame(baseFrame: String?) {
        if (baseFrame.isNullOrBlank()) {
            retryOrFail(null)
            return
        }
        awaitingCheck = true
        val page = navViewModel.currentPage?.let { KycPages.findPageEnum(it) }
            ?: KycPages.GOVERNMENT_DATA_VERIFICATION
        govViewModel.checkLiveness(
            image = baseFrame.encrypted(),
            page = page,
        )
    }

    private fun retryOrFail(code: String?) {
        if (remounts >= MAX_REMOUNTS) {
            navigateToErrorPage(FailedReasons.SELFIE_NO_CAPTURE.message)
            return
        }
        remounts += 1
        showShortToast(getString(R.string.liveness_try_again))
        val webView = hostedWebView ?: return
        webView.evaluateJavascript(
            "try { if (window.LivenessSDK) { LivenessSDK.destroy(); } } catch (e) {} startLiveness();",
            null,
        )
        Timber.d("Liveness remount code=%s", code)
    }

    private fun parse(payload: String): LivenessWidgetResult? {
        return try {
            LivenessWidgetResult.fromPayload(payload)
        } catch (error: JsonSyntaxException) {
            Timber.e(error, "Liveness result could not be read")
            navigateToErrorPage(FailedReasons.SELFIE_NO_CAPTURE.message)
            null
        } catch (error: IllegalStateException) {
            Timber.e(error, "Liveness result could not be read")
            navigateToErrorPage(FailedReasons.SELFIE_NO_CAPTURE.message)
            null
        }
    }

    override fun onDestroyView() {
        restoreChrome()
        hideFullscreen()
        val webView = hostedWebView
        hostedWebView = null
        if (webView != null) {
            webView.evaluateJavascript(
                "try { if (window.LivenessSDK) { LivenessSDK.destroy(); } } catch (e) {}",
                null,
            )
            webView.removeJavascriptInterface(BRIDGE_NAME)
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
        super.onDestroyView()
    }

    private fun hideFullscreen() {
        (fullscreenView?.parent as? ViewGroup)?.removeView(fullscreenView)
        fullscreenView = null
        fullscreenCallback?.onCustomViewHidden()
        fullscreenCallback = null
    }

    private fun safeReference(raw: String?): String {
        val value = raw?.trim().orEmpty()
        return if (REFERENCE_ID.matches(value)) value else ""
    }

    private fun safeBrandColor(raw: String?): String {
        val value = raw?.trim().orEmpty()
        return if (BRAND_COLOR.matches(value)) value else ""
    }

    private class LivenessJsBridge(
        private val onComplete: (String) -> Unit,
        private val onError: (String) -> Unit,
    ) {
        @android.webkit.JavascriptInterface
        fun onComplete(payload: String) {
            onComplete.invoke(payload)
        }

        @android.webkit.JavascriptInterface
        fun onError(payload: String) {
            onError.invoke(payload)
        }
    }

    companion object {
        private const val LIVENESS_HOST = "liveness.dojah.services"
        private const val HOST_ASSET = "liveness_host.html"
        private const val BRIDGE_NAME = "Android"
        private const val MAX_REMOUNTS = 2
        private val BRAND_COLOR = Regex("^#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$")
        private val REFERENCE_ID = Regex("^[0-9]{1,12}$")
    }
}
