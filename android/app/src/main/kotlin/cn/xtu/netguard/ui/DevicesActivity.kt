package cn.xtu.netguard.ui

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity

/**
 * Compatibility trampoline: Multi-Device Management now lives directly on the
 * floating bottom dock in [MainActivity]. Any legacy shortcut or notification
 * targeting [DevicesActivity] routes seamlessly to the Multi-Device dock tab.
 */
class DevicesActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_OPEN_TAB, MainActivity.TAB_DEVICES)
            }
        )
        finish()
    }
}
