// Works on Realme 7 Pro (Android 12 = API 31) and Samsung Galaxy A06 (Android 17 = API 37).
// Android Studio: New Project > Empty Views Activity, package com.mvhandmades.orders.
// Replace MainActivity.kt and AndroidManifest.xml with these files.
// app/build.gradle.kts -> compileSdk = 37, minSdk = 29, targetSdk = 37 (use 36 if SDK 37 is not installed yet; both run on both phones)
//   plugins { id("com.google.gms.google-services") }
//   dependencies { implementation(platform("com.google.firebase:firebase-bom:<latest>"))
//                  implementation("com.google.firebase:firebase-auth"); implementation("com.google.firebase:firebase-firestore")
//                  implementation("androidx.work:work-runtime-ktx:<latest>") }
// Put google-services.json (Firebase console > Project settings > Android app) into the app/ folder.
package com.mvhandmades.orders

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.text.InputType
import android.widget.*
import androidx.work.*
import com.google.android.gms.tasks.Tasks
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.*
import java.util.concurrent.TimeUnit

val db get() = FirebaseFirestore.getInstance()

@Suppress("UNCHECKED_CAST")
fun itemsOf(d: DocumentSnapshot) =
    (d.get("items") as? List<Map<String, Any>>)?.joinToString { "${it["name"]} x${it["qty"]}" } ?: ""

fun describe(d: DocumentSnapshot) =
    "${(d.getString("status") ?: "").uppercase()}  #${d.id.take(6).uppercase()}  ₹${d.get("total")} (COD)\n" +
        "${d.getString("name")}  •  ${d.getString("phone")}\n${d.getString("address")}\n${itemsOf(d)}" +
        (d.getString("note")?.takeIf { it.isNotBlank() }?.let { "\nNote: $it" } ?: "")

// Opens WhatsApp with the customer's chat and the greeting ready; you only tap Send
fun waIntent(d: DocumentSnapshot): Intent {
    var num = (d.getString("phone") ?: "").filter { it.isDigit() }
    if (num.length == 10) num = "91$num"   // Indian mobile without country code
    val msg = "Hello ${d.getString("name")}! 🌸 Thank you for shopping with MV Handmades.\n" +
        "Your order #${d.id.take(6).uppercase()} was placed successfully.\n${itemsOf(d)}\n" +
        "Total: ₹${d.get("total")} (Cash on Delivery). We will confirm your delivery shortly. Have a lovely day!"
    return Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$num?text=${Uri.encode(msg)}"))
}

// One alert per order, shared by the live service and the backup checker (no duplicates)
fun alert(c: Context, d: DocumentSnapshot) {
    val seen = c.getSharedPreferences("seen", 0)
    if (seen.getBoolean(d.id, false)) return
    seen.edit().putBoolean(d.id, true).apply()
    val nm = c.getSystemService(NotificationManager::class.java)
    nm.createNotificationChannel(NotificationChannel("orders", "New orders", NotificationManager.IMPORTANCE_HIGH))
    val open = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
    val wa = PendingIntent.getActivity(c, d.id.hashCode(), waIntent(d), PendingIntent.FLAG_IMMUTABLE)
    nm.notify(d.id.hashCode(), Notification.Builder(c, "orders")
        .setSmallIcon(android.R.drawable.ic_dialog_email)
        .setContentTitle("New COD order  ₹${d.get("total")}")
        .setContentText("${d.getString("name")}  •  ${d.getString("phone")}")
        .setStyle(Notification.BigTextStyle().bigText(describe(d)))
        .setContentIntent(open).setAutoCancel(true)
        .addAction(Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(c, android.R.drawable.ic_menu_send),
            "Send WhatsApp confirmation", wa).build())
        .build())
}

// Live listener: instant alerts while the phone lets the app keep running
class OrderService : Service() {
    private var reg: ListenerRegistration? = null
    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("live", "Listening", NotificationManager.IMPORTANCE_MIN))
        val n = Notification.Builder(this, "live").setSmallIcon(android.R.drawable.ic_popup_sync)
            .setContentTitle("MV Orders is listening for new orders").build()
        try {
            // The service type argument only exists from Android 14; Android 12 must use the plain call
            if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(1, n)
        } catch (e: Exception) { stopSelf(); return START_NOT_STICKY }
        if (FirebaseAuth.getInstance().currentUser == null) { stopSelf(); return START_NOT_STICKY }
        reg?.remove()
        reg = db.collection("orders").whereEqualTo("status", "new").addSnapshotListener { s, _ ->
            s?.documents?.forEach { alert(this, it) }
        }
        return START_STICKY
    }

    override fun onDestroy() { reg?.remove(); super.onDestroy() }
}

// Backup: every ~15 minutes Android wakes this to catch orders the live service missed
class PollWorker(c: Context, p: WorkerParameters) : Worker(c, p) {
    override fun doWork(): Result {
        if (FirebaseAuth.getInstance().currentUser == null) return Result.success()
        return try {
            Tasks.await(db.collection("orders").whereEqualTo("status", "new").get()).documents
                .forEach { alert(applicationContext, it) }
            Result.success()
        } catch (e: Exception) { Result.retry() }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (FirebaseAuth.getInstance().currentUser != null) c.startForegroundService(Intent(c, OrderService::class.java))
    }
}

class MainActivity : Activity() {
    private var reg: ListenerRegistration? = null

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        title = "MV Handmades orders"
        // Android 13+ asks for this; Android 12 allows notifications by default
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        if (!getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName))
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
    }

    override fun onResume() {
        super.onResume()
        if (FirebaseAuth.getInstance().currentUser == null) loginView() else ordersView()
    }

    override fun onPause() { reg?.remove(); super.onPause() }

    private fun loginView() {
        val e = EditText(this).apply { hint = "Owner email"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS }
        val p = EditText(this).apply { hint = "Password"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        val b = Button(this).apply {
            text = "Sign in"
            setOnClickListener {
                FirebaseAuth.getInstance().signInWithEmailAndPassword(e.text.toString().trim(), p.text.toString())
                    .addOnSuccessListener { ordersView() }
                    .addOnFailureListener { Toast.makeText(this@MainActivity, "Sign-in failed. Check email and password.", Toast.LENGTH_LONG).show() }
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; fitsSystemWindows = true
            addView(e); addView(p); addView(b)
        })
    }

    private fun ordersView() {
        startForegroundService(Intent(this, OrderService::class.java))
        WorkManager.getInstance(this).enqueueUniquePeriodicWork("poll", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<PollWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())

        val lv = ListView(this).apply { fitsSystemWindows = true }
        lv.addHeaderView(Button(this).apply { text = "Not getting alerts? Fix phone settings"; setOnClickListener { tips() } })
        setContentView(lv)
        getSharedPreferences("app", 0).let { if (!it.getBoolean("tips", false)) { it.edit().putBoolean("tips", true).apply(); tips() } }

        reg?.remove()
        reg = db.collection("orders").orderBy("at", Query.Direction.DESCENDING).addSnapshotListener { s, _ ->
            val docs = s?.documents ?: return@addSnapshotListener
            lv.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, docs.map { describe(it) })
            lv.setOnItemClickListener { _, _, i, _ -> if (i > 0) act(docs[i - 1]) }  // row 0 is the header button
        }
    }

    // Realme (ColorOS) and Samsung (One UI) stop background apps unless you allow them
    private fun tips() {
        val m = Build.MANUFACTURER.lowercase()
        val how = when {
            "realme" in m || "oppo" in m ->
                "Realme: open Settings > Apps > App management > MV Orders. Turn on Auto-launch and set Battery usage to Allow background activity. Then open Recent apps and lock MV Orders so it is not cleared."
            "samsung" in m ->
                "Samsung: open Settings > Battery > Background usage limits. Turn off Put unused apps to sleep and add MV Orders to Never sleeping apps."
            else -> "Allow notifications and unrestricted battery use for MV Orders in your phone settings."
        }
        AlertDialog.Builder(this).setTitle("Keep order alerts reliable")
            .setMessage("$how\n\nMenu names can differ slightly between software versions.")
            .setPositiveButton("Open app settings") { _, _ ->
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
            .setNegativeButton("Later", null).show()
    }

    private fun act(d: DocumentSnapshot) {
        val st = listOf("confirmed", "shipped", "delivered", "cancelled")
        AlertDialog.Builder(this).setTitle("Order #${d.id.take(6).uppercase()}")
            .setItems((st.map { "Mark $it" } + listOf("Call customer", "Send WhatsApp confirmation")).toTypedArray()) { _, i ->
                if (i < st.size) d.reference.update("status", st[i])
                else if (i > st.size) startActivity(waIntent(d))
                else startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(d.getString("phone") ?: ""))))
            }.show()
    }
}
