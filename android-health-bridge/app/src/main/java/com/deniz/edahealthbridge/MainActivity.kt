package com.deniz.edahealthbridge

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import kotlinx.coroutines.launch

class MainActivity : Activity() {
    private lateinit var status: TextView
    private val permissions = setOf(
        HealthPermission.getReadPermission(HeartRateRecord::class),
        HealthPermission.getReadPermission(RestingHeartRateRecord::class),
        HealthPermission.getReadPermission(OxygenSaturationRecord::class),
        HealthPermission.getReadPermission(SleepSessionRecord::class),
        HealthPermission.getReadPermission(StepsRecord::class)
    )

    private val requestPermissions = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) { granted ->
        if (granted.containsAll(permissions)) refreshSnapshot()
        else status.text = "مجوزهای Health Connect کامل نیست. برای خواندن هر نوع داده، مجوز مربوطه را فعال کن."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = TextView(this).apply { textSize = 16f; text = "در حال بررسی Health Connect…" }
        val connect = Button(this).apply {
            text = "اتصال / درخواست مجوزها"
            setOnClickListener { connectHealthConnect() }
        }
        val refresh = Button(this).apply {
            text = "خواندن داده و ذخیره برای EDA"
            setOnClickListener { refreshSnapshot() }
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            addView(status)
            addView(connect)
            addView(refresh)
        }
        setContentView(ScrollView(this).apply { addView(layout) })
        connectHealthConnect()
    }

    private fun connectHealthConnect() {
        val sdk = HealthConnectClient.getSdkStatus(this)
        if (sdk != HealthConnectClient.SDK_AVAILABLE) {
            status.text = "Health Connect در دسترس نیست یا باید از فروشگاه رسمی نصب/به‌روزرسانی شود. کد وضعیت: $sdk"
            return
        }
        val client = HealthConnectClient.getOrCreate(this)
        lifecycleScopeCompat {
            try {
                val granted = client.permissionController.getGrantedPermissions()
                if (granted.containsAll(permissions)) refreshSnapshot()
                else requestPermissions.launch(permissions)
            } catch (e: Exception) {
                status.text = "بررسی مجوزها ناموفق بود: ${e.message ?: "خطای نامشخص"}"
            }
        }
    }

    private fun refreshSnapshot() {
        if (HealthConnectClient.getSdkStatus(this) != HealthConnectClient.SDK_AVAILABLE) {
            status.text = "Health Connect در دسترس نیست."
            return
        }
        lifecycleScopeCompat {
            try {
                val client = HealthConnectClient.getOrCreate(this)
                val granted = client.permissionController.getGrantedPermissions()
                if (!granted.containsAll(permissions)) {
                    status.text = "ابتدا روی اتصال / درخواست مجوزها بزن و مجوزهای لازم را بده."
                    requestPermissions.launch(permissions)
                    return@lifecycleScopeCompat
                }
                val snapshot = HealthSnapshotReader(client).read()
                val path = SnapshotExporter(this@MainActivity).write(snapshot)
                status.text = "آخرین همگام‌سازی انجام شد.
فایل: $path

" +
                    "مقادیر ناموجود خالی می‌مانند؛ نصب Health Connect به‌تنهایی تضمین نمی‌کند دادهٔ Mi Band همگام شده باشد. " +
                    "در Zepp Life و Health Connect، مجوز همگام‌سازی و زمان آخرین داده را بررسی کن."
            } catch (e: SecurityException) {
                status.text = "مجوز داده‌ها رد شده یا منقضی است: ${e.message ?: ""}"
            } catch (e: Exception) {
                status.text = "خواندن داده ناموفق بود: ${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    private fun lifecycleScopeCompat(block: suspend () -> Unit) {
        kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.Main) { block() }
    }
}
