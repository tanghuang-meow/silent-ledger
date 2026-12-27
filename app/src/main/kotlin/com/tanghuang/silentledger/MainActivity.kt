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
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        val app = application as SilentLedgerApplication
        controller = LedgerUiController(
            appContext = applicationContext,
            repository = app.repository,
        )
        setContent {
            SilentLedgerApp(controller = controller)
        }
    }
}
