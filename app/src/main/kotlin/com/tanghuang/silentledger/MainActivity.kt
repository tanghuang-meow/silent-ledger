package com.tanghuang.silentledger

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.tanghuang.silentledger.data.LedgerUiController
import com.tanghuang.silentledger.ui.SilentLedgerApp

class MainActivity : ComponentActivity() {

    private lateinit var controller: LedgerUiController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Both Style A (rich sky canvas) & Style C (OLED obsidian) use crisp light status bar icons
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        controller = LedgerUiController(applicationContext)
        setContent {
            SilentLedgerApp(controller = controller)
        }
    }
}
