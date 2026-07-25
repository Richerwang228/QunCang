package com.wangzexiang.quncang

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import android.view.WindowManager
import android.widget.Toast
import com.wangzexiang.quncang.probe.AtomicJsonProbeSessionStore
import com.wangzexiang.quncang.ui.ArchiverApp
import com.wangzexiang.quncang.ui.quicksave.TelegramShareInbox
import com.wangzexiang.quncang.ui.quicksave.ShareIntentResult
import java.io.File

class MainActivity : ComponentActivity() {
    private val shareInbox: TelegramShareInbox by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        receiveShare(intent)
        if (BuildConfig.DEBUG) runCatching {
            AtomicJsonProbeSessionStore(File(filesDir, "gate-c"))
                .writeStartupLoadProof(android.os.Process.myPid())
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent {
            ArchiverApp(shareInbox = shareInbox)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receiveShare(intent)
    }

    private fun receiveShare(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_SHARE_PROCESSED, false) == true) return
        val result = shareInbox.accept(intent)
        if (result != ShareIntentResult.IGNORED) {
            // Keep the Intent routing identity stable for Android/ActivityScenario, but remove the
            // shared text and leave a one-shot marker so process recreation cannot replay it.
            intent?.apply {
                replaceExtras(Bundle().apply { putBoolean(EXTRA_SHARE_PROCESSED, true) })
            }
            setIntent(intent)
        }
        if (result == ShareIntentResult.INVALID_TEXT) {
            Toast.makeText(
                this,
                "这次分享里没有 Telegram 消息链接，请从消息菜单复制链接后再试。",
                Toast.LENGTH_LONG,
            ).show()
        } else if (result == ShareIntentResult.PERSISTENCE_ERROR) {
            Toast.makeText(
                this,
                "手机暂时无法安全保存这次分享，请解锁手机后再分享一次。",
                Toast.LENGTH_LONG,
            ).show()
        } else if (result == ShareIntentResult.QUEUE_FULL) {
            Toast.makeText(
                this,
                "待处理分享已满（最多 8 条）。请先处理已有分享；这次分享没有覆盖或删除旧内容。",
                Toast.LENGTH_LONG,
            ).show()
        } else if (result == ShareIntentResult.DUPLICATE) {
            Toast.makeText(this, "这条分享已在待处理列表中。", Toast.LENGTH_SHORT).show()
        }
    }

    private companion object {
        const val EXTRA_SHARE_PROCESSED = "com.wangzexiang.quncang.extra.SHARE_PROCESSED"
    }
}
