package org.maplibre.navigation.android.example.visteon.ui

import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import org.maplibre.android.location.permissions.PermissionsManager
import org.maplibre.navigation.android.example.R
import org.maplibre.navigation.android.example.databinding.ActivityVisteonMainBinding
import org.maplibre.navigation.android.example.visteon.bridge.VisteonNavigationBridge
import org.maplibre.navigation.android.example.visteon.comm.VisteonCommCoordinator
import org.maplibre.navigation.android.example.visteon.notifications.NotificationEventType
import org.maplibre.navigation.android.example.visteon.notifications.NotificationPresentationHelper
import org.maplibre.navigation.android.example.visteon.notifications.SupportedAppCategory
import org.maplibre.navigation.android.example.visteon.notifications.VisteonNotificationManager
import org.maplibre.navigation.android.example.visteon.notifications.VisteonNotificationState
import org.maplibre.navigation.android.example.visteon.settings.VisteonAppPreferences

enum class VisteonPrimaryTab {
    HOME,
    NAVIGATION,
    MUSIC,
    NOTIFICATIONS,
    SETTINGS
}

/**
 * Dedicated Day 6A Visteon Companion App shell hosting the 5 primary tabs
 * (Home, Navigation, Music, Notifications, Settings) without duplicating singleton managers
 * or dropping active Bluetooth / Media / Notification sessions on tab switches.
 */
class VisteonMainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVisteonMainBinding
    private var currentTab: VisteonPrimaryTab = VisteonPrimaryTab.HOME
    private var onLocationPermissionResultCallback: ((Boolean) -> Unit)? = null
    private val permissionsManager = PermissionsManager(object : org.maplibre.android.location.permissions.PermissionsListener {
        override fun onExplanationNeeded(permissionsToExplain: MutableList<String>?) {}
        override fun onPermissionResult(granted: Boolean) {
            VisteonCommCoordinator.refreshEnvironmentStatus()
            onLocationPermissionResultCallback?.invoke(granted)
            onLocationPermissionResultCallback = null
        }
    })

    private val tabFragments = mutableMapOf<VisteonPrimaryTab, Fragment>()
    private var btReceiverRegistered = false

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                VisteonCommCoordinator.onBluetoothAdapterStateChanged(state)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        VisteonAppPreferences.init(this)
        VisteonSystemBars.apply(this)
        VisteonCommCoordinator.init(this)

        binding = ActivityVisteonMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        if (!PermissionsManager.areLocationPermissionsGranted(this)) {
            permissionsManager.requestLocationPermissions(this)
        }

        if (savedInstanceState != null) {
            currentTab = runCatching {
                VisteonPrimaryTab.valueOf(
                    savedInstanceState.getString(KEY_SELECTED_TAB) ?: VisteonPrimaryTab.HOME.name
                )
            }.getOrDefault(VisteonPrimaryTab.HOME)
            VisteonPrimaryTab.entries.forEach { tab ->
                supportFragmentManager.findFragmentByTag(tab.name)?.let { tabFragments[tab] = it }
            }
        } else {
            resolveTabFromIntent(intent)?.let { currentTab = it }
        }

        setupBottomNavigation()
        binding.btnMainBannerDismiss.setOnClickListener {
            VisteonNotificationManager.dismissCurrentFromDashboard()
        }
        binding.cardMainNotificationBanner.setOnClickListener {
            selectTab(VisteonPrimaryTab.NOTIFICATIONS)
        }

        selectTab(currentTab)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                VisteonNotificationManager.state.collect { ns ->
                    renderMainNotificationBanner(ns)
                }
            }
        }
    }

    private fun renderMainNotificationBanner(ns: VisteonNotificationState) {
        val active = ns.primaryActiveAlert()
        // Notifications tab renders its own prominent active call/alert card; suppress duplicate top banner there.
        if (active == null || currentTab == VisteonPrimaryTab.NOTIFICATIONS) {
            binding.cardMainNotificationBanner.visibility = View.GONE
            return
        }
        val isCall = active.eventType == NotificationEventType.CALL_ALERT ||
            active.eventType == NotificationEventType.CALL_UPDATE
        val sim = if (active.isSimulated) "[SIM] " else ""
        val friendlyApp = NotificationPresentationHelper.resolveFriendlyAppName(
            active.appCategory,
            active.packageName,
            active.appName
        )
        binding.cardMainNotificationBanner.visibility = View.VISIBLE
        binding.tvMainBannerTitle.text = "$sim$friendlyApp${active.sender?.let { " • $it" } ?: ""}"
        binding.tvMainBannerBody.text = NotificationPresentationHelper.formatNotificationBody(
            active,
            ns.preferences.privacyMode
        )
        val colorRes = when {
            isCall || active.appCategory == SupportedAppCategory.PHONE_CALL -> R.color.visteon_app_call
            active.appCategory == SupportedAppCategory.WHATSAPP -> R.color.visteon_app_whatsapp
            active.appCategory == SupportedAppCategory.INSTAGRAM -> R.color.visteon_app_instagram
            else -> R.color.visteon_app_sms
        }
        binding.ivMainBannerIcon.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this@VisteonMainActivity, colorRes))
        binding.ivMainBannerIcon.setImageResource(
            if (isCall) R.drawable.ic_visteon_call else R.drawable.ic_visteon_chat
        )
    }

    override fun onStart() {
        super.onStart()
        if (!btReceiverRegistered) {
            ContextCompat.registerReceiver(
                this,
                bluetoothStateReceiver,
                IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            btReceiverRegistered = true
        }
        VisteonCommCoordinator.refreshEnvironmentStatus()
        VisteonNavigationBridge.verifySessionHealth()
    }

    override fun onResume() {
        super.onResume()
        VisteonSystemBars.apply(this)
        VisteonCommCoordinator.refreshEnvironmentStatus()
        VisteonNavigationBridge.verifySessionHealth()
    }

    override fun onStop() {
        super.onStop()
        if (btReceiverRegistered) {
            runCatching { unregisterReceiver(bluetoothStateReceiver) }
            btReceiverRegistered = false
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        resolveTabFromIntent(intent)?.let { selectTab(it) }
    }

    private fun resolveTabFromIntent(intent: Intent?): VisteonPrimaryTab? {
        val tabName = intent?.getStringExtra(EXTRA_SELECT_TAB) ?: return null
        return runCatching { VisteonPrimaryTab.valueOf(tabName) }.getOrNull()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_SELECTED_TAB, currentTab.name)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        permissionsManager.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

    fun selectTab(tab: VisteonPrimaryTab) {
        currentTab = tab
        val fm = supportFragmentManager
        val tx = fm.beginTransaction()

        val targetFragment = tabFragments[tab] ?: fm.findFragmentByTag(tab.name) ?: createFragment(tab).also {
            tabFragments[tab] = it
            tx.add(R.id.visteonFragmentContainer, it, tab.name)
        }
        tabFragments[tab] = targetFragment

        VisteonPrimaryTab.entries.forEach { entry ->
            val frag = tabFragments[entry] ?: fm.findFragmentByTag(entry.name)
            if (frag != null) {
                if (entry == tab) tx.show(frag) else tx.hide(frag)
            }
        }
        tx.commitAllowingStateLoss()
        renderBottomNavSelection(tab)
        renderMainNotificationBanner(VisteonNotificationManager.state.value)
    }

    fun openConnectionScreen() {
        startActivity(Intent(this, VisteonConnectionActivity::class.java))
    }

    fun requestLocationPermissions(onResult: ((Boolean) -> Unit)? = null) {
        onLocationPermissionResultCallback = onResult
        permissionsManager.requestLocationPermissions(this)
    }

    private fun setupBottomNavigation() {
        binding.tabHome.setOnClickListener { selectTab(VisteonPrimaryTab.HOME) }
        binding.tabNavigation.setOnClickListener { selectTab(VisteonPrimaryTab.NAVIGATION) }
        binding.tabMusic.setOnClickListener { selectTab(VisteonPrimaryTab.MUSIC) }
        binding.tabNotifications.setOnClickListener { selectTab(VisteonPrimaryTab.NOTIFICATIONS) }
        binding.tabSettings.setOnClickListener { selectTab(VisteonPrimaryTab.SETTINGS) }
    }

    private fun renderBottomNavSelection(selected: VisteonPrimaryTab) {
        val activeColor = ContextCompat.getColor(this, R.color.white)
        val inactiveColor = ContextCompat.getColor(this, R.color.visteon_text_muted)

        val entries = listOf(
            Triple(VisteonPrimaryTab.HOME, binding.tabHome, binding.ivTabHome to binding.tvTabHome),
            Triple(VisteonPrimaryTab.NAVIGATION, binding.tabNavigation, binding.ivTabNavigation to binding.tvTabNavigation),
            Triple(VisteonPrimaryTab.MUSIC, binding.tabMusic, binding.ivTabMusic to binding.tvTabMusic),
            Triple(VisteonPrimaryTab.NOTIFICATIONS, binding.tabNotifications, binding.ivTabNotifications to binding.tvTabNotifications),
            Triple(VisteonPrimaryTab.SETTINGS, binding.tabSettings, binding.ivTabSettings to binding.tvTabSettings)
        )
        entries.forEach { (tab, container, views) ->
            val isSelected = tab == selected
            container.setBackgroundResource(if (isSelected) R.drawable.bg_bottom_nav_selected else 0)
            views.first.setColorFilter(if (isSelected) activeColor else inactiveColor)
            views.second.setTextColor(if (isSelected) activeColor else inactiveColor)
        }
    }

    private fun createFragment(tab: VisteonPrimaryTab): Fragment {
        return when (tab) {
            VisteonPrimaryTab.HOME -> VisteonHomeFragment()
            VisteonPrimaryTab.NAVIGATION -> VisteonNavigationFragment()
            VisteonPrimaryTab.MUSIC -> VisteonMusicFragment()
            VisteonPrimaryTab.NOTIFICATIONS -> VisteonNotificationsFragment()
            VisteonPrimaryTab.SETTINGS -> VisteonSettingsFragment()
        }
    }

    companion object {
        private const val KEY_SELECTED_TAB = "selected_tab"
        const val EXTRA_SELECT_TAB = "extra_select_tab"
    }
}
