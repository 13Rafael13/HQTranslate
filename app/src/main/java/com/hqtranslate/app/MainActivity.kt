package com.hqtranslate.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.hqtranslate.app.overlay.ScreenTranslatorService
import com.hqtranslate.app.ui.HQTranslateAppUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {

    private lateinit var app: HQTranslateApp

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, ScreenTranslatorService::class.java).apply {
                putExtra(ScreenTranslatorService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenTranslatorService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
        } else {
            Toast.makeText(this, "Permissão de captura de tela cancelada.", Toast.LENGTH_SHORT).show()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Optional on Android 13+; service still works */ }

    private val modelFilePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            importLocalLlmModel(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as HQTranslateApp

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        setContent {
            HQTranslateAppUi(
                app = app,
                hasOverlayPermission = { Settings.canDrawOverlays(this) },
                onRequestOverlayPermission = {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                },
                onStartFloatingService = { startCapturePermissionFlow() },
                onStopFloatingService = {
                    val stopIntent = Intent(this, ScreenTranslatorService::class.java).apply {
                        action = ScreenTranslatorService.ACTION_STOP
                    }
                    startService(stopIntent)
                },
                onPickLocalLlmModel = {
                    modelFilePickerLauncher.launch(arrayOf("*/*"))
                }
            )
        }
    }

    override fun onResume() {
        super.onResume()
        app.ramManager.refreshTelemetry()
    }

    private fun startCapturePermissionFlow() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Primeiro ative a permissão 'Sobrepor a outros apps'.",
                Toast.LENGTH_LONG
            ).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            return
        }
        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjectionLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    private fun importLocalLlmModel(uri: Uri) {
        Toast.makeText(this, "Importando modelo local...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val copiedPath = withContext(Dispatchers.IO) {
                runCatching {
                    val modelsDir = File(filesDir, "models").apply { mkdirs() }
                    val target = File(modelsDir, "mini_llm_revisor.task")
                    contentResolver.openInputStream(uri)?.use { input ->
                        target.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                    target.absolutePath
                }.getOrNull()
            }
            if (copiedPath != null) {
                app.preferences.update { it.copy(localLlmModelPath = copiedPath) }
                Toast.makeText(
                    this@MainActivity,
                    "Mini-LLM pronta! Será carregada sob demanda.",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                Toast.makeText(
                    this@MainActivity,
                    "Não foi possível importar o arquivo de modelo.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }
}
