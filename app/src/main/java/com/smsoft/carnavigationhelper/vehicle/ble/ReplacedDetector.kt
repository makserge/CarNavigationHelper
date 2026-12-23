package com.smsoft.carnavigationhelper.vehicle.ble

// Why did this device lose the adapter? One short scan after the link failed: when the adapter is paired (bonded flag) and
// its advertised bond generation differs from the one stored when this device paired, another device took it over
// (automatic bond replacement). The caller shows "paired with another device" instead of "the adapter does not answer".
class ReplacedDetector(
    private val scan: ScanTransport,
    private val scheduler: Scheduler,
    private val timeoutMs: Long = 8_000,
) {
    private var timer: Cancelable? = null
    private var done: ((Boolean) -> Unit)? = null

    val running: Boolean get() = done != null

    // [done] gets true (replaced) or false (same generation, or nothing seen in time). One check at a time
    fun check(address: String, storedGen: Int, done: (Boolean) -> Unit) {
        scheduler.post {
            if (this.done != null) return@post
            this.done = done
            val ok = scan.start(
                com.smsoft.carnavigationhelper.vehicle.ble.BleVehicleLink.UUID_SERVICE,
                object : ScanListener {
                    override fun onResult(device: ScannedDevice) {
                        scheduler.post {
                            val adv = device.adv
                            if (this@ReplacedDetector.done == null || device.address != address || adv == null) return@post
                            if (adv.compat != AdvCompat.OK) return@post
                            finish(adv.bonded && adv.gen != storedGen)
                        }
                    }

                    override fun onFailed(code: Int) {
                        scheduler.post { finish(false) }
                    }
                },
            )
            if (!ok) return@post finish(false)
            timer = scheduler.postDelayed(timeoutMs) { finish(false) }
        }
    }

    fun cancel() {
        scheduler.post {
            timer?.cancel()
            timer = null
            if (done != null) scan.stop()
            done = null
        }
    }

    private fun finish(replaced: Boolean) {
        val d = done ?: return
        done = null
        timer?.cancel()
        timer = null
        scan.stop()
        d(replaced)
    }
}
