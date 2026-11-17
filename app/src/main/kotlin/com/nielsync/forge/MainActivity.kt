package com.nielsync.forge

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.ViewModelProvider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import com.nielsync.forge.ui.ForgeScreen
import com.nielsync.forge.ui.ForgeViewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val viewModel = ViewModelProvider(this)[ForgeViewModel::class.java]
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                ForgeScreen(viewModel)
            }
        }
    }
}
