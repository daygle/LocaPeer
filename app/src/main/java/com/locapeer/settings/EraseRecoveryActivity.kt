package com.locapeer.settings

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.locapeer.MainActivity
import com.locapeer.R
import kotlin.concurrent.thread

/** A separate process keeps partially erased state away from Room and normal app components. */
class EraseRecoveryActivity : Activity() {
    private lateinit var progress: ProgressBar
    private lateinit var message: TextView
    private lateinit var retry: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        progress = ProgressBar(this)
        message = TextView(this).apply {
            text = getString(R.string.settings_erase_identity_failed_message)
            textSize = 18f
        }
        retry = Button(this).apply {
            text = getString(R.string.common_try_again)
            setOnClickListener { recover() }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
            addView(progress)
            addView(message)
            addView(retry)
        })
        recover()
    }

    private fun recover() {
        showFailure(false)
        thread(name = "identity-erase") {
            // The lock covers both cleanup and reopening, including concurrent Activity instances.
            val result = runCatching { IdentityErase.recover(applicationContext) }
            runOnUiThread {
                if (result.isSuccess) openApp() else {
                    showFailure(true)
                }
            }
        }
    }

    /** The message says that data is left, so it must not show while the erase is still running. */
    private fun showFailure(failed: Boolean) {
        progress.visibility = if (failed) View.GONE else View.VISIBLE
        message.visibility = if (failed) View.VISIBLE else View.GONE
        retry.visibility = message.visibility
    }

    private fun openApp() {
        try {
            // A clean launch starts a new main process; recovery holds no app singletons.
            startActivity(Intent(this, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            ))
            finish()
        } finally {
            Process.killProcess(Process.myPid())
        }
    }
}
