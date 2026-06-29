package com.v2ray.ang.ui

import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.core.CoreServiceManager
import com.v2ray.ang.dto.entities.ServersCache
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.SubscriptionUpdater
import com.v2ray.ang.viewmodel.MainViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Simplified free-VPN home screen.
 *
 * This activity replaces the visible UI but reuses the original engine entirely:
 * connection, real-ping, sorting and the subscription fetch all go through the
 * existing MainViewModel / CoreServiceManager / MmkvManager. No proxy logic is
 * reimplemented here.
 */
class HomeActivity : AppCompatActivity() {

    private val PREF_AUTO_MODE = "pref_home_auto_mode"

    private val vm: MainViewModel by viewModels()

    private lateinit var btnPower: Button
    private lateinit var tvStatus: TextView
    private lateinit var tvServerName: TextView
    private lateinit var tvServerPing: TextView
    private lateinit var cardServer: View
    private lateinit var loadingView: View
    private lateinit var tvLoading: TextView

    private var dialogAdapter: HomeServerAdapter? = null

    private val requestVpnPermission =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (it.resultCode == RESULT_OK) startCore()
        }

    private val autoMode: Boolean
        get() = MmkvManager.decodeSettingsBool(PREF_AUTO_MODE, true)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)

        btnPower = findViewById(R.id.btn_power)
        tvStatus = findViewById(R.id.tv_status)
        tvServerName = findViewById(R.id.tv_server_name)
        tvServerPing = findViewById(R.id.tv_server_ping)
        cardServer = findViewById(R.id.card_server)
        loadingView = findViewById(R.id.layout_loading)
        tvLoading = findViewById(R.id.tv_loading)

        // Make sure auto-sort after test is on, so ping results reorder the list.
        MmkvManager.encodeSettings(AppConfig.PREF_AUTO_SORT_AFTER_TEST, true)

        vm.subscriptionId = "" // show / update all servers
        vm.startListenBroadcast()
        vm.initAssets(assets)
        SubscriptionUpdater.sync() // keep periodic background refresh of the source

        vm.isRunning.observe(this) { running -> applyRunningState(running == true) }
        vm.updateListAction.observe(this) { onListChanged() }

        btnPower.setOnClickListener { onPowerClicked() }
        cardServer.setOnClickListener { showServerDialog() }
        findViewById<ImageButton>(R.id.btn_settings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        refreshSelectedServerCard()
        initialLoad()
    }

    override fun onResume() {
        super.onResume()
        refreshSelectedServerCard()
    }

    /**
     * On entry: fetch servers from the remote source, show them, then auto real-ping.
     */
    private fun initialLoad() {
        setLoading(true, "Loading servers...")
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                runCatching { vm.updateConfigViaSubAll() }
            }
            vm.reloadServerList()
            setLoading(false, "")
            if (vm.serversCache.isNotEmpty()) {
                // Auto real-ping the current group; sorting happens automatically when done.
                runCatching { vm.testAllRealPing() }
            }
            refreshSelectedServerCard()
        }
    }

    private fun onListChanged() {
        if (autoMode && vm.isRunning.value != true) {
            pickLowestPingServer()
        }
        refreshSelectedServerCard()
        dialogAdapter?.submit(vm.serversCache.toList())
    }

    /**
     * In auto mode pick the server with the lowest valid ping (list is already sorted).
     */
    private fun pickLowestPingServer() {
        val list = vm.serversCache
        if (list.isEmpty()) return
        val best = list.minByOrNull {
            val d = MmkvManager.decodeServerAffiliationInfo(it.guid)?.testDelayMillis ?: 0L
            if (d <= 0L) Long.MAX_VALUE else d
        } ?: list.first()
        MmkvManager.setSelectServer(best.guid)
    }

    private fun onPowerClicked() {
        if (vm.isRunning.value == true) {
            CoreServiceManager.stopVService(this)
            return
        }
        // Not running: if auto, choose the best server first.
        if (autoMode) pickLowestPingServer()

        if (MmkvManager.getSelectServer().isNullOrEmpty()) {
            tvStatus.text = "No server available"
            return
        }

        if (SettingsManager.isVpnMode()) {
            val intent = VpnService.prepare(this)
            if (intent == null) startCore() else requestVpnPermission.launch(intent)
        } else {
            startCore()
        }
    }

    private fun startCore() {
        if (MmkvManager.getSelectServer().isNullOrEmpty()) {
            tvStatus.text = "No server available"
            return
        }
        CoreServiceManager.startVService(this)
    }

    private fun applyRunningState(running: Boolean) {
        if (running) {
            btnPower.text = "Disconnect"
            btnPower.setBackgroundResource(R.drawable.bg_power_on)
            tvStatus.text = "Connected"
        } else {
            btnPower.text = "Connect"
            btnPower.setBackgroundResource(R.drawable.bg_power_off)
            tvStatus.text = "Not connected"
        }
    }

    private fun refreshSelectedServerCard() {
        val selected = MmkvManager.getSelectServer()
        val name = selected?.let { MmkvManager.decodeServerConfig(it)?.remarks }
        if (name.isNullOrEmpty()) {
            tvServerName.text = if (autoMode) "Auto (best ping)" else "No server selected"
            tvServerPing.text = ""
        } else {
            tvServerName.text = if (autoMode) "Auto: $name" else name
            val delay = selected.let { MmkvManager.decodeServerAffiliationInfo(it)?.testDelayMillis } ?: 0L
            tvServerPing.text = if (delay > 0L) "${delay} ms" else ""
        }
    }

    private fun setLoading(show: Boolean, text: String) {
        loadingView.visibility = if (show) View.VISIBLE else View.GONE
        if (text.isNotEmpty()) tvLoading.text = text
    }

    // ---------------- Server selection dialog ----------------

    private fun showServerDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_home_servers, null)
        val recycler = view.findViewById<RecyclerView>(R.id.recycler_servers)
        recycler.layoutManager = LinearLayoutManager(this)

        val dialog = AlertDialog.Builder(this).setView(view).create()

        val adapter = HomeServerAdapter(vm.serversCache.toList()) { cache ->
            MmkvManager.setSelectServer(cache.guid)
            MmkvManager.encodeSettings(PREF_AUTO_MODE, false) // manual choice exits auto
            refreshSelectedServerCard()
            dialog.dismiss()
        }
        dialogAdapter = adapter
        recycler.adapter = adapter

        view.findViewById<TextView>(R.id.row_auto).setOnClickListener {
            MmkvManager.encodeSettings(PREF_AUTO_MODE, true)
            pickLowestPingServer()
            refreshSelectedServerCard()
            dialog.dismiss()
        }

        view.findViewById<ImageButton>(R.id.btn_refresh).setOnClickListener {
            lifecycleScope.launch {
                tvLoading.text = "Updating..."
                setLoading(true, "Updating...")
                withContext(Dispatchers.IO) { runCatching { vm.updateConfigViaSubAll() } }
                vm.reloadServerList()
                setLoading(false, "")
                if (vm.serversCache.isNotEmpty()) runCatching { vm.testAllRealPing() }
                adapter.submit(vm.serversCache.toList())
            }
        }

        view.findViewById<ImageButton>(R.id.btn_reping).setOnClickListener {
            if (vm.serversCache.isNotEmpty()) runCatching { vm.testAllRealPing() }
        }

        dialog.setOnDismissListener { dialogAdapter = null }
        dialog.show()
    }

    // ---------------- Adapter ----------------

    private inner class HomeServerAdapter(
        private var items: List<ServersCache>,
        private val onClick: (ServersCache) -> Unit
    ) : RecyclerView.Adapter<HomeServerAdapter.VH>() {

        fun submit(newItems: List<ServersCache>) {
            items = newItems
            notifyDataSetChanged()
        }

        inner class VH(val root: View) : RecyclerView.ViewHolder(root) {
            val name: TextView = root.findViewById(R.id.item_name)
            val ping: TextView = root.findViewById(R.id.item_ping)
        }

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_home_server, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.name.text = item.profile.remarks
            val delay = MmkvManager.decodeServerAffiliationInfo(item.guid)?.testDelayMillis ?: 0L
            holder.ping.text = if (delay > 0L) "${delay} ms" else "-"
            holder.root.setOnClickListener { onClick(item) }
        }
    }
}
