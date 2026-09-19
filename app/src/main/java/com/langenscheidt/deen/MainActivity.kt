package com.langenscheidt.deen

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dagger.hilt.android.AndroidEntryPoint

/**
 * PLACEHOLDER — Gate 0 scaffolding, replaced in Phase 3.
 *
 * Its only job is to prove the toolchain: that AGP accepts the JDK, that Hilt
 * and Compose codegen run, and that a release-signed APK installs and launches
 * on the S25 Ultra. It renders text and nothing else.
 *
 * Phase 3 replaces this with the Navigation Compose host and the Diagnostics
 * screen. Do not grow this file -- if it is acquiring logic, that logic belongs
 * in :core:data behind a ViewModel.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    GateZeroPlaceholder()
                }
            }
        }
    }
}

@Composable
private fun GateZeroPlaceholder() {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("German Dictionary", style = MaterialTheme.typography.headlineMedium)
        Text(
            "Gate 0 scaffolding. If you are reading this on the device, the " +
                "toolchain works: Gradle, AGP, Kotlin, Compose and Hilt all ran.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            "Next: Phase 3 — asset extraction, Diagnostics screen, navigation.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
