package org.maplibre.navigation.android.example.visteon.ui

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import org.maplibre.navigation.android.example.databinding.ActivityVisteonDeveloperToolsBinding
import org.maplibre.navigation.android.example.visteon.ble.DeveloperDiagnosticsCategory
import org.maplibre.navigation.android.example.visteon.ble.DiagnosticEntryMode
import org.maplibre.navigation.android.example.visteon.ble.VisteonBleDiagnosticsActivity

/**
 * Developer Tools hub organized into Navigation, Bluetooth, Music, and Notification Diagnostics.
 */
class VisteonDeveloperToolsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVisteonDeveloperToolsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        VisteonSystemBars.apply(this)
        binding = ActivityVisteonDeveloperToolsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnBackDevTools.setOnClickListener { finish() }
        binding.btnOpenAllDiagnostics.setOnClickListener {
            openDiagnostics(DeveloperDiagnosticsCategory.ALL, DiagnosticEntryMode.ALL_CATEGORIES)
        }
        binding.cardDevNavDiag.setOnClickListener {
            openDiagnostics(DeveloperDiagnosticsCategory.NAVIGATION, DiagnosticEntryMode.SINGLE_CATEGORY)
        }
        binding.cardDevBtDiag.setOnClickListener {
            openDiagnostics(DeveloperDiagnosticsCategory.BLUETOOTH, DiagnosticEntryMode.SINGLE_CATEGORY)
        }
        binding.cardDevMusicDiag.setOnClickListener {
            openDiagnostics(DeveloperDiagnosticsCategory.MUSIC, DiagnosticEntryMode.SINGLE_CATEGORY)
        }
        binding.cardDevNotifDiag.setOnClickListener {
            openDiagnostics(DeveloperDiagnosticsCategory.NOTIFICATION, DiagnosticEntryMode.SINGLE_CATEGORY)
        }
    }

    override fun onResume() {
        super.onResume()
        VisteonSystemBars.apply(this)
    }

    private fun openDiagnostics(
        category: DeveloperDiagnosticsCategory,
        entryMode: DiagnosticEntryMode
    ) {
        val intent = Intent(this, VisteonBleDiagnosticsActivity::class.java)
            .putExtra(VisteonBleDiagnosticsActivity.EXTRA_CATEGORY, category.name)
            .putExtra(VisteonBleDiagnosticsActivity.EXTRA_ENTRY_MODE, entryMode.name)
        startActivity(intent)
    }
}
