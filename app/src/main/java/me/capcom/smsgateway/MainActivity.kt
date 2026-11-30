package me.capcom.smsgateway

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.MediatorLiveData
import com.google.android.material.tabs.TabLayoutMediator
import me.capcom.smsgateway.databinding.ActivityMainBinding
import me.capcom.smsgateway.helpers.LocaleHelper
import me.capcom.smsgateway.modules.gateway.GatewayService
import me.capcom.smsgateway.modules.gateway.GatewaySettings
import me.capcom.smsgateway.modules.localserver.LocalServerService
import me.capcom.smsgateway.modules.localserver.LocalServerSettings
import me.capcom.smsgateway.modules.orchestrator.OrchestratorService
import me.capcom.smsgateway.ui.HolderFragment
import me.capcom.smsgateway.ui.HomeFragment
import me.capcom.smsgateway.ui.SettingsFragment
import me.capcom.smsgateway.ui.dialogs.AdminPinDialogFragment
import org.koin.android.ext.android.inject

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    // In-memory only: always starts locked on launch and re-locks on background
    private var isAdminUnlocked: Boolean = false

    private val localServerSvc: LocalServerService by inject()
    private val gatewaySvc: GatewayService by inject()
    private val orchestratorSvc: OrchestratorService by inject()
    private val localServerSettings: LocalServerSettings by inject()
    private val gatewaySettings: GatewaySettings by inject()

    private val lockScreenPermissionsRequest = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        orchestratorSvc.start(applicationContext, false)
    }

    private val serviceStateLiveData by lazy {
        object : MediatorLiveData<Boolean>() {
            private var gatewayStatus = false
            private var localServerStatus = false

            init {
                addSource(gatewaySvc.isActiveLiveData(this@MainActivity)) {
                    gatewayStatus = it
                    value = gatewayStatus || localServerStatus
                }
                addSource(localServerSvc.isActiveLiveData(this@MainActivity)) {
                    localServerStatus = it
                    value = gatewayStatus || localServerStatus
                }
            }
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.onAttach(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val adapter = FragmentsAdapter(this)
        binding.viewPager.adapter = adapter

        TabLayoutMediator(binding.tabLayout, binding.viewPager) { tab, position ->
            when (position) {
                0 -> tab.apply {
                    text = getString(R.string.tab_text_home)
                    setIcon(R.drawable.ic_home)
                }

                1 -> tab.apply {
                    text = getString(R.string.tab_text_messages)
                    setIcon(R.drawable.ic_sms)
                }

                2 -> tab.apply {
                    text = getString(R.string.tab_text_settings)
                    setIcon(R.drawable.ic_advanced)
                }
            }
        }.attach()

        setupAdminLockOverlay()
        applyLockUiState()

        processIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        processIntent(intent)
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            lockAdmin()
        }
    }

    private fun setupAdminLockOverlay() {
        supportFragmentManager.setFragmentResultListener(
            AdminPinDialogFragment.REQUEST_KEY,
            this
        ) { _, bundle ->
            if (AdminPinDialogFragment.isUnlocked(bundle)) {
                unlockAdmin()
            }
        }

        binding.adminLockOverlay.buttonAdminUnlock.setOnClickListener {
            if (supportFragmentManager.findFragmentByTag(AdminPinDialogFragment.TAG) == null) {
                AdminPinDialogFragment.newInstance()
                    .show(supportFragmentManager, AdminPinDialogFragment.TAG)
            }
        }

        binding.adminLockOverlay.buttonLockStartService.setOnClickListener {
            startServiceFromLockScreen()
        }

        updateLockServiceStatus(serviceStateLiveData.value ?: false)
        serviceStateLiveData.observe(this) { isRunning ->
            updateLockServiceStatus(isRunning)
        }
    }

    private fun updateLockServiceStatus(isRunning: Boolean) {
        val overlay = binding.adminLockOverlay
        val textColor = ContextCompat.getColor(
            this,
            if (isRunning) R.color.lock_status_running_text else R.color.lock_status_stopped_text
        )
        val bgColor = ContextCompat.getColor(
            this,
            if (isRunning) R.color.lock_status_running_bg else R.color.lock_status_stopped_bg
        )
        val strokeColor = ContextCompat.getColor(
            this,
            if (isRunning) R.color.lock_status_running_stroke else R.color.lock_status_stopped_stroke
        )

        overlay.textServiceStatus.text = getString(
            if (isRunning) R.string.lock_service_running else R.string.lock_service_stopped
        )
        overlay.textServiceStatus.setTextColor(textColor)
        overlay.viewStatusDot.backgroundTintList = ColorStateList.valueOf(textColor)
        overlay.cardStatusBadge.setCardBackgroundColor(bgColor)
        overlay.cardStatusBadge.strokeColor = strokeColor

        // Only show "Start Service" when service is stopped; never expose "Stop Service" while locked
        overlay.buttonLockStartService.isVisible = !isRunning
    }

    private fun startServiceFromLockScreen() {
        if (serviceStateLiveData.value == true) {
            return
        }

        val canStartLocal = localServerSettings.enabled
        val canStartCloud = gatewaySettings.enabled && gatewaySettings.registrationInfo != null
        if (!canStartLocal && !canStartCloud) {
            Toast.makeText(
                this,
                getString(R.string.lock_server_not_configured),
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val permissionsRequired = listOfNotNull(
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_SMS,
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.SEND_SMS,
            Manifest.permission.RECEIVE_MMS,
            Manifest.permission.READ_PHONE_NUMBERS.takeIf {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
            },
        ).filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (permissionsRequired.isEmpty()) {
            orchestratorSvc.start(applicationContext, false)
        } else {
            lockScreenPermissionsRequest.launch(permissionsRequired.toTypedArray())
        }
    }

    private fun unlockAdmin() {
        isAdminUnlocked = true
        applyLockUiState()
    }

    private fun lockAdmin() {
        isAdminUnlocked = false
        hideSoftKeyboard()
        dismissOpenDialogs(supportFragmentManager)
        applyLockUiState()
    }

    private fun applyLockUiState() {
        binding.mainContentContainer.isVisible = isAdminUnlocked
        binding.adminLockOverlay.root.isVisible = !isAdminUnlocked
    }

    private fun hideSoftKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        val token = currentFocus?.windowToken ?: binding.root.windowToken
        imm?.hideSoftInputFromWindow(token, 0)
    }

    private fun dismissOpenDialogs(fm: FragmentManager) {
        for (fragment in fm.fragments) {
            if (fragment is DialogFragment) {
                fragment.dismissAllowingStateLoss()
            }
            if (fragment.isAdded) {
                dismissOpenDialogs(fragment.childFragmentManager)
            }
        }
    }

    private fun processIntent(intent: Intent) {
        val tabIndex = intent.getIntExtra(EXTRA_TAB_INDEX, TAB_INDEX_HOME)

        binding.viewPager.currentItem = tabIndex
    }

    class FragmentsAdapter(activity: AppCompatActivity) :
        androidx.viewpager2.adapter.FragmentStateAdapter(activity) {

        override fun getItemCount(): Int = 3

        override fun createFragment(position: Int): Fragment {
            return when (position) {
                0 -> HomeFragment.newInstance()
                1 -> HolderFragment.newInstance()
                else -> SettingsFragment.newInstance()
            }
        }

    }

    companion object {
        const val TAB_INDEX_HOME = 0
        const val TAB_INDEX_MESSAGES = 1
        const val TAB_INDEX_SETTINGS = 2

        private const val EXTRA_TAB_INDEX = "tabIndex"

        fun starter(context: Context, tabIndex: Int): Intent {
            return Intent(context, MainActivity::class.java).apply {
                putExtra(EXTRA_TAB_INDEX, tabIndex)
            }
        }
    }
}
