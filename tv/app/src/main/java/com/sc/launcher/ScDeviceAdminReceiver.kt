package com.sc.launcher

import android.app.admin.DeviceAdminReceiver

/**
 * Device admin receiver (v1.3.8) — the endpoint of the
 * res/xml/device_admin.xml policies. The admin exists for ONE
 * purpose: DevicePolicyManager.lockNow() (phone Power Off). It holds
 * only the force-lock policy. No callback does anything here; the
 * receiver must simply exist for the system to grant the admin.
 */
class ScDeviceAdminReceiver : DeviceAdminReceiver()
