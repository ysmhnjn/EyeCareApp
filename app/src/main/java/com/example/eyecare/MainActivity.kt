package com.example.eyecare

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.eyecare.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private companion object {
        const val TAG = "EyeCareDiag"
    }

    private lateinit var binding: ActivityMainBinding

    /** 刷新 UI 时置 true，避免 setChecked/setProgress 反向触发写入 */
    private var isRefreshing = false

    private val adbCommand: String
        get() = "adb shell pm grant $packageName android.permission.WRITE_SECURE_SETTINGS"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.tvPermCmd.text = adbCommand
        setupListeners()
        refresh()
    }

    override fun onResume() {
        super.onResume()
        // 回到前台时重新读取（用户可能刚在系统设置里改过，或刚执行完 adb 授权）
        refresh()
    }

    private fun setupListeners() {
        binding.btnCopy.setOnClickListener { copyToClipboard(adbCommand) }
        binding.btnRecheck.setOnClickListener { refresh() }

        binding.btnDetect.setOnClickListener {
            EyeCareController.clearManual(this)
            refresh()
            toast("已清除手动配置并重新探测")
        }

        binding.btnSaveManual.setOnClickListener { saveManual() }

        binding.btnClearManual.setOnClickListener {
            EyeCareController.clearManual(this)
            binding.etKeyAct.text?.clear()
            binding.etKeyTemp.text?.clear()
            binding.etTempMin.text?.clear()
            binding.etTempMax.text?.clear()
            refresh()
        }

        binding.switchEyeCare.setOnCheckedChangeListener { _, isChecked ->
            if (isRefreshing) return@setOnCheckedChangeListener
            val r = EyeCareController.resolve(this) ?: return@setOnCheckedChangeListener
            runCatching { EyeCareController.setActivated(this, r, isChecked) }
                .onFailure { toast(getString(R.string.apply_failed, it.message)) }
            refreshRaw()
        }

        binding.seekWarmth.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(
                seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean
            ) {
                binding.tvWarmthValue.text = getString(R.string.warmth_value, progress)
                Log.d(TAG, "onProgressChanged progress=$progress fromUser=$fromUser isRefreshing=$isRefreshing")
                if (isRefreshing || !fromUser) return
                val r = EyeCareController.resolve(this@MainActivity)
                if (r == null) {
                    Log.w(TAG, "resolve() 返回 null，无法写入")
                    return
                }
                runCatching {
                    // 护眼没开时拖滑块看不到效果，先自动开启总开关
                    if (!EyeCareController.isActivated(this@MainActivity, r)) {
                        EyeCareController.setActivated(this@MainActivity, r, true)
                        isRefreshing = true
                        binding.switchEyeCare.isChecked = true
                        isRefreshing = false
                    }
                    val ok = EyeCareController.setWarmth(this@MainActivity, r, progress)
                    Log.d(
                        TAG,
                        "setWarmth key=${r.temperatureKey} store=${r.profile.store} " +
                            "progress=$progress ok=$ok now=${EyeCareController.getRawTemperature(this@MainActivity, r)}"
                    )
                    if (!ok) toast("系统拒绝写入 ${r.temperatureKey}")
                }.onFailure {
                    Log.e(TAG, "写入异常", it)
                    toast(getString(R.string.apply_failed, it.message))
                }
                refreshRaw()
            }

            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {}
        })
    }

    private fun refresh() {
        isRefreshing = true
        try {
            val granted = EyeCareController.hasSecurePermission(this)
            Log.d(
                TAG,
                "refresh granted=$granted canWriteSystem=${android.provider.Settings.System.canWrite(this)}"
            )
            binding.tvPermStatus.text = getString(if (granted) R.string.granted else R.string.not_granted)
            binding.tvPermStatus.setTextColor(
                ContextCompat.getColor(this, if (granted) R.color.good else R.color.bad)
            )

            val enabled = granted
            binding.switchEyeCare.isEnabled = enabled
            binding.seekWarmth.isEnabled = enabled
            binding.btnSaveManual.isEnabled = enabled
            binding.btnDetect.isEnabled = enabled

            val r = EyeCareController.resolve(this)
            if (r == null) {
                binding.tvVendor.text = getString(R.string.vendor_unknown)
                binding.switchEyeCare.isChecked = false
                binding.seekWarmth.progress = 0
                binding.tvWarmthValue.text = getString(R.string.warmth_value, 0)
                binding.tvRawTemp.text = getString(R.string.raw_temp, "—")
            } else {
                binding.tvVendor.text = getString(R.string.vendor, r.displayName)
                binding.switchEyeCare.isChecked = EyeCareController.isActivated(this, r)
                val warmth = EyeCareController.getWarmth(this, r)
                binding.seekWarmth.progress = warmth
                binding.tvWarmthValue.text = getString(R.string.warmth_value, warmth)
                refreshRaw()
            }
            loadManualIntoFields()
        } finally {
            isRefreshing = false
        }
    }

    private fun refreshRaw() {
        val r = EyeCareController.resolve(this) ?: return
        binding.tvRawTemp.text = getString(
            R.string.raw_temp, EyeCareController.getRawTemperature(this, r)
        )
    }

    private fun loadManualIntoFields() {
        val m = EyeCareController.manualResolved(this) ?: return
        binding.etKeyAct.setText(m.activatedKey)
        binding.etKeyTemp.setText(m.temperatureKey)
        binding.etTempMin.setText(m.profile.tempMin.toString())
        binding.etTempMax.setText(m.profile.tempMax.toString())
    }

    private fun saveManual() {
        val act = binding.etKeyAct.text?.toString()?.trim().orEmpty()
        val temp = binding.etKeyTemp.text?.toString()?.trim().orEmpty()
        val min = binding.etTempMin.text?.toString()?.toIntOrNull() ?: 0
        val max = binding.etTempMax.text?.toString()?.toIntOrNull() ?: 100
        if (act.isEmpty() || temp.isEmpty()) {
            toast("开关键名和色温键名都要填写")
            return
        }
        EyeCareController.saveManual(this, act, temp, min, max)
        refresh()
        toast("已保存并应用")
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("adb", text))
        toast(getString(R.string.copied))
    }

    private fun toast(msg: String) =
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
