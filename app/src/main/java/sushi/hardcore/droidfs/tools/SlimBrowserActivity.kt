package sushi.hardcore.droidfs.tools

import android.graphics.Bitmap
import android.os.Bundle
import android.util.Log
import android.view.inputmethod.EditorInfo
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.addCallback
import sushi.hardcore.droidfs.R
import sushi.hardcore.droidfs.Tool
import sushi.hardcore.droidfs.databinding.ActivitySlimBrowserBinding

/**
 * Minimal WebView based browser.
 */
class SlimBrowserActivity : DrawerHostActivity() {
    companion object {
        private const val TAG = "SlimBrowser"
        private const val HTTP_PREFIX = "http://"
        private const val HTTPS_PREFIX = "https://"
    }

    override val tool = Tool.SLIM_BROWSER

    private lateinit var binding: ActivitySlimBrowserBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySlimBrowserBinding.inflate(layoutInflater, contentContainer, true)
        binding.buttonGo.setOnClickListener { loadFromInput() }
        binding.editUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                loadFromInput()
                true
            } else {
                false
            }
        }
        with(binding.webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
        }
        binding.webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                binding.progress.progress = newProgress
            }
        }
        binding.webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                binding.editUrl.setText(url)
                binding.progress.progress = 0
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (request?.isForMainFrame != true) {
                    return
                }
                Log.e(TAG, "failed to load page: ${request.url}, error code: ${error?.errorCode}")
                Toast.makeText(
                    this@SlimBrowserActivity,
                    getString(R.string.slim_browser_page_error, error?.description ?: ""),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        val restored = savedInstanceState?.let { binding.webView.restoreState(it) }
        if (restored == null) {
            loadUrl(getString(R.string.slim_browser_home_url))
        }
        onBackPressedDispatcher.addCallback(this) {
            if (binding.webView.canGoBack()) {
                binding.webView.goBack()
            } else {
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        }
    }

    private fun loadFromInput() {
        loadUrl(binding.editUrl.text.toString())
    }

    private fun loadUrl(rawUrl: String) {
        val url = rawUrl.trim()
        if (url.isEmpty()) {
            Log.w(TAG, "empty URL, nothing to load")
            return
        }
        val normalized = if (url.startsWith(HTTP_PREFIX) || url.startsWith(HTTPS_PREFIX)) {
            url
        } else {
            HTTPS_PREFIX + url
        }
        binding.editUrl.setText(normalized)
        binding.webView.loadUrl(normalized)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::binding.isInitialized) {
            binding.webView.saveState(outState)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::binding.isInitialized) {
            binding.webView.destroy()
        }
    }
}
