package com.example.sdcard_encryption

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private val testFileName = "atm_test_log.txt"
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private lateinit var sdCardManager: SdCardManager
    private lateinit var tvOutput: TextView
    private var volumeCallback: StorageManager.StorageVolumeCallback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        sdCardManager = SdCardManager(this)
        tvOutput = findViewById(R.id.tvOutput)

        findViewById<Button>(R.id.btnCheckVolumes).setOnClickListener { refreshVolumes() }
        findViewById<Button>(R.id.btnWriteTest).setOnClickListener { runBackupTest() }
        findViewById<Button>(R.id.btnReadTest).setOnClickListener { runReadTest() }
        findViewById<Button>(R.id.btnOpenSettings).setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            } else {
                startActivity(Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS))
            }
        }

        registerVolumeListener()
    }

    override fun onResume() {
        super.onResume()
        refreshVolumes()
    }

    private fun refreshVolumes() {
        ioExecutor.execute {
            try {
                val report = sdCardManager.inspectStorage()
                runOnUiThread { tvOutput.text = report.summaryText }
            } catch (t: Throwable) {
                runOnUiThread { tvOutput.text = "ERROR: ${t.javaClass.simpleName}: ${t.message}" }
            }
        }
    }

    private fun runBackupTest() {
        ioExecutor.execute {
            try {
                val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                val content = buildString {
                    appendLine("Hitachi ATM R&D Test Log")
                    appendLine("Timestamp: $timestamp")
                    appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})")
                }
                val result = sdCardManager.stageAndBackupTestFile(testFileName, content)
                runOnUiThread { tvOutput.text = result.message }
            } catch (t: Throwable) {
                runOnUiThread { tvOutput.text = "ERROR: ${t.javaClass.simpleName}: ${t.message}" }
            }
        }
    }

    private fun runReadTest() {
        ioExecutor.execute {
            try {
                val output = sdCardManager.readFromSdVault(testFileName)
                runOnUiThread { tvOutput.text = output }
            } catch (t: Throwable) {
                runOnUiThread { tvOutput.text = "ERROR: ${t.javaClass.simpleName}: ${t.message}" }
            }
        }
    }

    private fun registerVolumeListener() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val sm = getSystemService(Context.STORAGE_SERVICE) as StorageManager
            val callback = object : StorageManager.StorageVolumeCallback() {
                override fun onStateChanged(volume: StorageVolume) {
                    refreshVolumes()
                }
            }
            volumeCallback = callback
            sm.registerStorageVolumeCallback(ioExecutor, callback)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            volumeCallback?.let {
                val sm = getSystemService(Context.STORAGE_SERVICE) as StorageManager
                sm.unregisterStorageVolumeCallback(it)
            }
        }
        ioExecutor.shutdown()
    }
}
