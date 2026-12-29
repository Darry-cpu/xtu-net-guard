package cn.xtu.netguard.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import cn.xtu.netguard.R

class KeepAliveGuideActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_keepalive_guide)

        findViewById<android.widget.ImageButton>(R.id.btnBack).setOnClickListener {
            HapticHelper.tick(it)
            finish()
        }

        val brand = "${Build.MANUFACTURER} ${Build.MODEL}"
        findViewById<TextView>(R.id.tvOemSummary).text =
            "当前设备：$brand (Android ${Build.VERSION.RELEASE})\n如需开启通知栏常驻和 Wi-Fi 自动感知，建议将本应用加入省电白名单。"

        findViewById<Button>(R.id.btnOpenBatterySettings).setOnClickListener {
            HapticHelper.click(it)
            val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            runCatching { startActivity(intent) }.onFailure {
                Toast.makeText(this, "无法直接打开电池设置，请点击下方按钮进入应用详情", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<Button>(R.id.btnOpenAppDetails).setOnClickListener {
            HapticHelper.click(it)
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
            }
            startActivity(intent)
        }
    }
}
