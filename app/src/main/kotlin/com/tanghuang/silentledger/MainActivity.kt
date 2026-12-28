package com.tanghuang.silentledger

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.tanghuang.silentledger.data.LedgerViewModel
import com.tanghuang.silentledger.ui.SilentLedgerApp

class MainActivity : ComponentActivity() {

    // Retained cleanly across dark mode toggles & configuration changes (A09)
    private val viewModel: LedgerViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        setContent {
            SilentLedgerApp(viewModel = viewModel)
        }
    }
}
