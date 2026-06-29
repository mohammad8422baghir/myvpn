package com.v2ray.ang.ui

import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.animation.Animation
import android.view.animation.LinearInterpolator
import android.view.animation.RotateAnimation
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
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
 * Vexa home screen.
 *
 * Replaces the visible UI but reuses the original engine entirely (connection,
 * real-ping, sorting, subscription fetch) through MainViewModel / CoreServiceManager /
 * MmkvManager. Extends BaseActivity so the chosen language/locale is applied; theme
 * (day/night) is applied app-wide in AngApplication and via @color resources here.
 */
class HomeActivity : BaseActivity() {

    private val PREF_AUTO_MODE = "pref_home_auto_mode"

    private val vm: MainViewModel by viewModels()

    private lateinit var btnPower: Button
    private lateinit var tvStatus: TextView
    private lateinit var tvCheckHint: TextView
    private lateinit var tvLive: TextView
    private lateinit var tvServerName: TextView
    private lateinit var tvServerPing: TextView
    private lateinit var cardServer: View
    private lateinit var loadingView: View
    private lateinit var loadingRing: ImageView
    private lateinit var tvLoading: TextView
    private lateinit var tvLoadingSub: TextView

    private var dialogAdapter: HomeServerAdapter? = null
    private var dialogStatus: TextView? = null
    private var isTesting = false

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
        tvCheckHint = findViewById(R.id.tv_check_hint)
        tvLive = findViewById(R.id.tv_live)
        tvServerName = findViewById(R.id.tv_server_name)
        tvServerPing = findViewById(R.id.tv_server_ping)
        cardServer = findViewById(R.id.card_server)
        loadingView = findViewById(R.id.layout_loading)
        loadingRing = findViewById(R.id.loading_ring)
        tvLoading = findViewById(R.id.tv_loading)
        tvLoadingSub = findViewById(R.id.tv_loading_sub)

        // Keep auto-sort after test on, so ping results reorder the list automatically.
        MmkvManager.encodeSettings(AppConfig.PREF_AUTO_SORT_AFTER_TEST, true)

        vm.subscriptionId = "" // show / update all servers
        vm.startListenBroadcast()
        vm.initAssets(assets)
        SubscriptionUpdater.sync()

        vm.isRunning.observe(this) { running -> applyRunningState(running == true) }
        vm.updateListAction.observe(this) { pos -> onListChanged(pos ?: -1) }
        vm.updateTestResultAction.observe(this) { text -> onTestResult(text) }

        btnPower.setOnClickListener { onPowerClicked() }
        cardServer.setOnClickListener { showServerDialog() }
        tvCheckHint.setOnClickListener { checkCurrentConnection() }
        tvStatus.setOnClickListener { if (vm.isRunning.value == true) checkCurrentConnection() }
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

    // ---------------- Loading animation ----------------

    private fun startRingSpin() {
        val spin = RotateAnimation(
            0f, 360f,
            Animation.RELATIVE_TO_SELF, 0.5f,
            Animation.RELATIVE_TO_SELF, 0.5f
        )
        spin.duration = 1000
        spin.repeatCount = Animation.INFINITE
        spin.interpolator = LinearInterpolator()
        loadingRing.startAnimation(spin)
    }

    private fun setLoading(show: Boolean, title: String? = null, sub: String? = null) {
        loadingView.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            startRingSpin()
            title?.let { tvLoading.text = it }
            sub?.let { tvLoadingSub.text = it }
        } else {
            loadingRing.clearAnimation()
        }
    }

    // ---------------- Initial load ----------------

    private fun initialLoad() {
        setLoading(true, "Loading servers...", "Fetching configuration")
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { runCatching { vm.updateConfigViaSubAll() } }
            vm.reloadServerList()
            if (vm.serversCache.isEmpty()) {
                setLoading(false)
                tvServerName.text = "No servers (check your connection)"
                tvServerPing.text = ""
            } else {
                tvLoadingSub.text = "Testing servers..."
                isTesting = true
                showLive("Testing servers...")
                runCatching { vm.testAllRealPing() }
                setLoading(false)
            }
            refreshSelectedServerCard()
        }
    }

    // ---------------- Engine state callbacks ----------------

    private fun onListChanged(pos: Int) {
        if (pos == -1) {
            if (isTesting) {
                isTesting = false
                hideLive()
            }
            if (autoMode && vm.isRunning.value != true) pickLowestPingServer()
            refreshSelectedServerCard()
            dialogAdapter?.submit(vm.serversCache.toList())
        } else {
            dialogAdapter?.submit(vm.serversCache.toList())
            if (autoMode && vm.isRunning.value != true) {
                pickLowestPingServer()
                refreshSelectedServerCard()
            }
        }
    }

    private fun onTestResult(text: String?) {
        if (text.isNullOrEmpty()) return
        showLive(text)
        dialogStatus?.let {
            it.visibility = View.VISIBLE
            it.text = text
        }
    }

    private fun pickLowestPingServer() {
        val list = vm.serversCache
        if (list.isEmpty()) return
        val best = list.minByOrNull {
            val d = MmkvManager.decodeServerAffiliationInfo(it.guid)?.testDelayMillis ?: 0L
            if (d <= 0L) Long.MAX_VALUE else d
        } ?: list.first()
        MmkvManager.setSelectServer(best.guid)
    }

    // ---------------- Connect / disconnect ----------------

    private fun onPowerClicked() {
        if (vm.isRunning.value == true) {
            CoreServiceManager.stopVService(this)
            return
        }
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

    private fun checkCurrentConnection() {
        if (vm.isRunning.value != true) return
        showLive("Checking connection...")
        runCatching { vm.testCurrentServerRealPing() }
    }

    private fun applyRunningState(running: Boolean) {
        if (running) {
            btnPower.text = "Disconnect"
            btnPower.setBackgroundResource(R.drawable.bg_power_on)
            tvStatus.text = "Connected"
            tvCheckHint.visibility = View.VISIBLE
        } else {
            btnPower.text = "Connect"
            btnPower.setBackgroundResource(R.drawable.bg_power_off)
            tvStatus.text = "Not connected"
            tvCheckHint.visibility = View.GONE
            if (!isTesting) hideLive()
        }
    }

    // ---------------- Helpers ----------------

    private fun showLive(text: String) {
        tvLive.text = text
        tvLive.visibility = View.VISIBLE
    }

    private fun hideLive() {
        tvLive.visibility = View.GONE
    }

    private fun pingText(delay: Long): String = when {
        delay > 0L -> "$delay ms"
        delay < 0L -> "-1 ms"
        else -> "\u2014"
    }

    private fun refreshSelectedServerCard() {
        val selected = MmkvManager.getSelectServer()
        val name = selected?.let { MmkvManager.decodeServerConfig(it)?.remarks }
        if (name.isNullOrEmpty()) {
            tvServerName.text = if (autoMode) "Auto (best ping)" else "No server selected"
            tvServerPing.text = ""
        } else {
            tvServerName.text = if (autoMode) "Auto: $name" else name
            val delay = MmkvManager.decodeServerAffiliationInfo(selected)?.testDelayMillis ?: 0L
            tvServerPing.text = if (delay != 0L) pingText(delay) else ""
        }
    }

    // ---------------- Server selection dialog ----------------

    private fun showServerDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_home_servers, null)
        val recycler = view.findViewById<RecyclerView>(R.id.recycler_servers)
        recycler.layoutManager = LinearLayoutManager(this)
        dialogStatus = view.findViewById(R.id.tv_dialog_status)

        val dialog = AlertDialog.Builder(this).setView(view).create()

        val adapter = HomeServerAdapter(vm.serversCache.toList()) { cache ->
            MmkvManager.setSelectServer(cache.guid)
            MmkvManager.encodeSettings(PREF_AUTO_MODE, false)
            refreshSelectedServerCard()
            dialog.dismiss()
        }
        dialogAdapter = adapter
        recycler.adapter = adapter

        if (isTesting) {
            dialogStatus?.visibility = View.VISIBLE
            dialogStatus?.text = "Testing servers..."
        }

        view.findViewById<TextView>(R.id.row_auto).setOnClickListener {
            MmkvManager.encodeSettings(PREF_AUTO_MODE, true)
            pickLowestPingServer()
            refreshSelectedServerCard()
            dialog.dismiss()
        }

        view.findViewById<ImageButton>(R.id.btn_refresh).setOnClickListener {
            lifecycleScope.launch {
                dialogStatus?.visibility = View.VISIBLE
                dialogStatus?.text = "Updating servers..."
                withContext(Dispatchers.IO) { runCatching { vm.updateConfigViaSubAll() } }
                vm.reloadServerList()
                adapter.submit(vm.serversCache.toList())
                if (vm.serversCache.isNotEmpty()) {
                    isTesting = true
                    showLive("Testing servers...")
                    dialogStatus?.text = "Testing servers..."
                    runCatching { vm.testAllRealPing() }
                } else {
                    dialogStatus?.text = "No servers found"
                }
            }
        }

        view.findViewById<ImageButton>(R.id.btn_reping).setOnClickListener {
            if (vm.serversCache.isNotEmpty()) {
                isTesting = true
                showLive("Testing servers...")
                dialogStatus?.visibility = View.VISIBLE
                dialogStatus?.text = "Testing servers..."
                runCatching { vm.testAllRealPing() }
            }
        }

        dialog.setOnDismissListener {
            dialogAdapter = null
            dialogStatus = null
        }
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
            holder.ping.text = pingText(delay)
            holder.root.setOnClickListener { onClick(item) }
        }
    }
}
