package com.pixelscreenshare.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.ViewModelProvider
import com.pixelscreenshare.app.diagnostic.DiagnosticScreen
import com.pixelscreenshare.app.diagnostic.DiagnosticViewModel
import com.pixelscreenshare.app.ui.theme.PixelScreenShareTheme

class MainActivity : ComponentActivity() {

    private lateinit var diagnosticViewModel: DiagnosticViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        diagnosticViewModel = ViewModelProvider(this)[DiagnosticViewModel::class.java]

        setContent {
            PixelScreenShareTheme {
                DiagnosticScreen(viewModel = diagnosticViewModel)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::diagnosticViewModel.isInitialized) {
            diagnosticViewModel.refreshPermissions()
        }
    }
}