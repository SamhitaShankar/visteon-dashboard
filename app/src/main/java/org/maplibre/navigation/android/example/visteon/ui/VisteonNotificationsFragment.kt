package org.maplibre.navigation.android.example.visteon.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch
import org.maplibre.navigation.android.example.R
import org.maplibre.navigation.android.example.databinding.FragmentVisteonNotificationsBinding
import org.maplibre.navigation.android.example.databinding.ItemVisteonNotificationBinding
import org.maplibre.navigation.android.example.visteon.ble.DeveloperDiagnosticsCategory
import org.maplibre.navigation.android.example.visteon.ble.VisteonBleDiagnosticsActivity
import org.maplibre.navigation.android.example.visteon.media.VisteonNotificationListenerService
import org.maplibre.navigation.android.example.visteon.notifications.NotificationEventType
import org.maplibre.navigation.android.example.visteon.notifications.NotificationPresentationHelper
import org.maplibre.navigation.android.example.visteon.notifications.NotificationPrivacyMode
import org.maplibre.navigation.android.example.visteon.notifications.SupportedAppCategory
import org.maplibre.navigation.android.example.visteon.notifications.VisteonNotificationEvent
import org.maplibre.navigation.android.example.visteon.notifications.VisteonNotificationManager
import org.maplibre.navigation.android.example.visteon.notifications.VisteonNotificationState
import org.maplibre.navigation.android.example.visteon.settings.VisteonAppPreferences

enum class NotificationListFilter {
    ALL,
    MESSAGES,
    CALLS
}

class VisteonNotificationsFragment : Fragment() {

    private var _binding: FragmentVisteonNotificationsBinding? = null
    private val binding get() = _binding!!

    private var activeFilter = NotificationListFilter.ALL
    private lateinit var adapter: NotificationHistoryAdapter

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentVisteonNotificationsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        adapter = NotificationHistoryAdapter()
        binding.rvNotificationsList.apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = this@VisteonNotificationsFragment.adapter
        }

        binding.btnNotifOpenDevOrSettings.setOnClickListener {
            if (VisteonAppPreferences.settings.value.developerModeEnabled) {
                startActivity(
                    Intent(requireContext(), VisteonBleDiagnosticsActivity::class.java)
                        .putExtra(VisteonBleDiagnosticsActivity.EXTRA_CATEGORY, DeveloperDiagnosticsCategory.NOTIFICATION.name)
                )
            } else {
                (activity as? VisteonMainActivity)?.selectTab(VisteonPrimaryTab.SETTINGS)
            }
        }

        binding.btnNotifTabGrantAccess.setOnClickListener {
            startActivity(VisteonNotificationListenerService.createNotificationAccessSettingsIntent())
        }
        binding.btnNotifTabDismissCurrent.setOnClickListener {
            VisteonNotificationManager.dismissCurrentFromDashboard()
        }
        binding.btnNotifTabClearHistory.setOnClickListener {
            VisteonNotificationManager.clearHistory()
        }

        binding.tabNotifFilterAll.setOnClickListener { updateFilter(NotificationListFilter.ALL) }
        binding.tabNotifFilterMessages.setOnClickListener { updateFilter(NotificationListFilter.MESSAGES) }
        binding.tabNotifFilterCalls.setOnClickListener { updateFilter(NotificationListFilter.CALLS) }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                VisteonNotificationManager.state.collect { ns ->
                    renderState(ns)
                }
            }
        }
    }

    private fun updateFilter(filter: NotificationListFilter) {
        activeFilter = filter
        val activeColor = ContextCompat.getColor(requireContext(), R.color.white)
        val inactiveColor = ContextCompat.getColor(requireContext(), R.color.visteon_text_secondary)

        val tabs = listOf(
            NotificationListFilter.ALL to binding.tabNotifFilterAll,
            NotificationListFilter.MESSAGES to binding.tabNotifFilterMessages,
            NotificationListFilter.CALLS to binding.tabNotifFilterCalls
        )
        tabs.forEach { (tabFilter, view) ->
            val selected = tabFilter == filter
            view.setBackgroundResource(if (selected) R.drawable.bg_bottom_nav_selected else 0)
            view.setTextColor(if (selected) activeColor else inactiveColor)
        }
        renderState(VisteonNotificationManager.state.value)
    }

    private fun renderState(ns: VisteonNotificationState) {
        binding.cardNotifTabAccessRequired.visibility =
            if (ns.hasNotificationAccess) View.GONE else View.VISIBLE

        val activeAlert = ns.primaryActiveAlert()
        if (activeAlert != null) {
            binding.cardNotifActivePopup.visibility = View.VISIBLE
            val simTag = if (activeAlert.isSimulated) "[SIM] " else ""
            val isCall = activeAlert.eventType == NotificationEventType.CALL_ALERT ||
                activeAlert.eventType == NotificationEventType.CALL_UPDATE
            val friendlyApp = NotificationPresentationHelper.resolveFriendlyAppName(
                activeAlert.appCategory,
                activeAlert.packageName,
                activeAlert.appName
            )
            val fixedTime = NotificationPresentationHelper.formatFixedTimestamp(activeAlert.timestampMs)
            binding.tvNotifActiveBannerTitle.text = if (isCall) {
                "$simTag$friendlyApp • ${activeAlert.sender ?: "Incoming call"}"
            } else {
                "$simTag$friendlyApp${activeAlert.sender?.let { " • $it" } ?: ""}"
            }
            val bodyStatus = NotificationPresentationHelper.formatNotificationBody(
                activeAlert,
                ns.preferences.privacyMode
            )
            binding.tvNotifActiveBannerBody.text = "$bodyStatus • $fixedTime"
            binding.tvNotifActiveBannerHint.text = "Hides on dashboard only"

            val colorRes = when {
                isCall || activeAlert.appCategory == SupportedAppCategory.PHONE_CALL -> R.color.visteon_app_call
                activeAlert.appCategory == SupportedAppCategory.WHATSAPP -> R.color.visteon_app_whatsapp
                activeAlert.appCategory == SupportedAppCategory.INSTAGRAM -> R.color.visteon_app_instagram
                else -> R.color.visteon_app_sms
            }
            binding.ivNotifActiveBannerIcon.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(requireContext(), colorRes))
            binding.ivNotifActiveBannerIcon.setImageResource(
                if (isCall) R.drawable.ic_visteon_call else R.drawable.ic_visteon_chat
            )
        } else {
            binding.cardNotifActivePopup.visibility = View.GONE
        }

        val combined = filterHistoryForDisplay(ns, activeFilter)

        adapter.privacyMode = ns.preferences.privacyMode
        adapter.submitList(combined)
        binding.btnNotifTabClearHistory.isEnabled = ns.history.isNotEmpty()
        binding.rvNotificationsList.visibility = if (combined.isEmpty()) View.GONE else View.VISIBLE
        binding.tvNotifTabEmpty.visibility = if (combined.isEmpty()) View.VISIBLE else View.GONE
        if (combined.isEmpty() && !ns.preferences.historyEnabled) {
            binding.tvNotifTabEmpty.text = "Notification history is disabled in Settings."
        } else if (combined.isEmpty() && activeAlert != null) {
            binding.tvNotifTabEmpty.text = "No other notifications in history."
        } else if (combined.isEmpty()) {
            binding.tvNotifTabEmpty.text = "No notifications yet.\nSMS, WhatsApp, Instagram & incoming calls appear here."
        }
    }

    private class NotificationHistoryAdapter :
        ListAdapter<VisteonNotificationEvent, NotificationHistoryAdapter.VH>(DIFF) {

        var privacyMode: NotificationPrivacyMode = NotificationPrivacyMode.SENDER_AND_PREVIEW

        class VH(val binding: ItemVisteonNotificationBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemVisteonNotificationBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(b)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val evt = getItem(position)
            val ctx = holder.binding.root.context
            val isCall = evt.eventType == NotificationEventType.CALL_ALERT || evt.eventType == NotificationEventType.CALL_UPDATE
            val simTag = if (evt.isSimulated) "[SIM] " else ""
            val friendlyApp = NotificationPresentationHelper.resolveFriendlyAppName(
                evt.appCategory,
                evt.packageName,
                evt.appName
            )
            holder.binding.tvNotifItemAppName.text = when {
                isCall && evt.callState?.equals("RINGING", ignoreCase = true) == true ->
                    "${simTag}Incoming Call • $friendlyApp"
                isCall -> "${simTag}Call • $friendlyApp"
                else -> "$simTag$friendlyApp"
            }
            holder.binding.tvNotifItemTime.text = NotificationPresentationHelper.formatFixedTimestamp(evt.timestampMs)
            holder.binding.tvNotifItemSender.text = listOfNotNull(evt.sender, evt.groupName).joinToString(" • ")
                .ifBlank { friendlyApp }
            holder.binding.tvNotifItemPreview.text = NotificationPresentationHelper.formatNotificationBody(
                evt,
                privacyMode
            )

            val colorRes = when {
                isCall || evt.appCategory == SupportedAppCategory.PHONE_CALL -> R.color.visteon_app_call
                evt.appCategory == SupportedAppCategory.WHATSAPP -> R.color.visteon_app_whatsapp
                evt.appCategory == SupportedAppCategory.INSTAGRAM -> R.color.visteon_app_instagram
                else -> R.color.visteon_app_sms
            }
            holder.binding.ivNotifItemIcon.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(ctx, colorRes))
            holder.binding.ivNotifItemIcon.setImageResource(
                if (isCall) R.drawable.ic_visteon_call else R.drawable.ic_visteon_chat
            )
        }

        companion object {
            private val DIFF = object : DiffUtil.ItemCallback<VisteonNotificationEvent>() {
                override fun areItemsTheSame(a: VisteonNotificationEvent, b: VisteonNotificationEvent) =
                    a.eventId == b.eventId

                override fun areContentsTheSame(a: VisteonNotificationEvent, b: VisteonNotificationEvent) =
                    a == b
            }
        }
    }

    companion object {
        internal fun filterHistoryForDisplay(
            ns: VisteonNotificationState,
            filter: NotificationListFilter,
            nowMs: Long = System.currentTimeMillis()
        ): List<VisteonNotificationEvent> {
            val activeAlert = ns.primaryActiveAlert(nowMs)
            val activeId = activeAlert?.eventId
            val activeCallHash = ns.activeCall?.systemKeyHash
            return ns.history.filter { item ->
                val isCurrentlyRenderedInActiveCard = activeId != null && item.eventId == activeId
                val isActiveCallHash = activeCallHash != null &&
                    item.systemKeyHash == activeCallHash &&
                    (item.eventType == NotificationEventType.CALL_ALERT ||
                        item.callState?.equals("RINGING", ignoreCase = true) == true ||
                        item.callState?.equals("ONGOING", ignoreCase = true) == true)
                !isCurrentlyRenderedInActiveCard && !isActiveCallHash
            }.filter { evt ->
                when (filter) {
                    NotificationListFilter.ALL -> true
                    NotificationListFilter.MESSAGES -> evt.eventType == NotificationEventType.MESSAGE
                    NotificationListFilter.CALLS -> evt.eventType == NotificationEventType.CALL_ALERT ||
                        evt.eventType == NotificationEventType.CALL_UPDATE
                }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
