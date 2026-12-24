package com.blamechris.bedjetlocal

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.blamechris.bedjetlocal.ui.BedJetTheme
import com.blamechris.bedjetlocal.ui.Root

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val host = application as BedJetApp
        setContent { BedJetTheme { Root(host) } }
    }
}
