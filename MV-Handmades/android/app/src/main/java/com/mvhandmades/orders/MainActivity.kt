package com.mvhandmades.orders
import androidx.compose.ui.geometry.Offset
import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.core.view.WindowCompat
import androidx.work.*
import androidx.work.Constraints as WorkConstraints
import com.google.android.gms.tasks.Tasks
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.SetOptions
import com.google.firebase.Timestamp
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.launch

// ---------------------------------------------------------
// APP CONFIGURATION
// ---------------------------------------------------------

private const val NOTIFICATION_CHANNEL = "orders"
private const val SERVICE_CHANNEL = "live"

private const val SETTINGS_PREFS = "app_settings"
private const val KEY_DARK_MODE = "dark_mode"
private const val KEY_MONITORING = "monitor_orders"

private const val INCOME_LEDGER = "income_ledger"
private const val INCOME_SETTINGS = "income_settings"
private const val INCOME_SETTINGS_DOCUMENT = "main"

val db get() = FirebaseFirestore.getInstance()

// ---------------------------------------------------------
// FIREBASE AND ORDER HELPERS
// ---------------------------------------------------------

@Suppress("UNCHECKED_CAST")
fun itemsOf(d: DocumentSnapshot): String {
    return (d.get("items") as? List<Map<String, Any>>)
        ?.joinToString { "${it["name"]} x${it["qty"]}" } ?: ""
}

fun describe(d: DocumentSnapshot): String {
    return "${(d.getString("status") ?: "").uppercase()}  " +
        "#${d.id.take(6).uppercase()}  ₹${d.get("total")} (COD)\n" +
        "${d.getString("name")}  •  ${d.getString("phone")}\n" +
        "${d.getString("address")}\n${itemsOf(d)}" +
        (d.getString("note")?.takeIf { it.isNotBlank() }
            ?.let { "\nNote: $it" } ?: "")
}

fun waIntent(d: DocumentSnapshot): Intent {
    var num = (d.getString("phone") ?: "").filter { it.isDigit() }
    if (num.length == 10) num = "91$num"

    val msg =
        "Hello ${d.getString("name")}! 🌸 Thank you for shopping with MV Handmades.\n" +
            "Your order #${d.id.take(6).uppercase()} was placed successfully.\n" +
            "${itemsOf(d)}\nTotal: ₹${d.get("total")} (Cash on Delivery). " +
            "We will confirm your delivery shortly. Have a lovely day!"

    return Intent(
        Intent.ACTION_VIEW,
        Uri.parse("https://wa.me/$num?text=${Uri.encode(msg)}")
    )
}

// ---------------------------------------------------------
// INCOME HELPERS
// ---------------------------------------------------------

fun orderAmount(order: DocumentSnapshot): Double {
    return (order.get("total") as? Number)?.toDouble()
        ?: order.getString("total")?.toDoubleOrNull()
        ?: 0.0
}

fun formatMoney(amount: Double): String {
    return NumberFormat.getCurrencyInstance(
        Locale("en", "IN")
    ).format(amount)
}

fun formatOrderDate(timestamp: Timestamp?): String {
    if (timestamp == null) return "Not recorded"

    return SimpleDateFormat(
        "dd MMM yyyy, hh:mm a",
        Locale.getDefault()
    ).format(timestamp.toDate())
}

fun isInCurrentMonth(timestamp: Timestamp?): Boolean {
    if (timestamp == null) return false

    val delivered = Calendar.getInstance().apply {
        time = timestamp.toDate()
    }
    val now = Calendar.getInstance()

    return delivered.get(Calendar.YEAR) == now.get(Calendar.YEAR) &&
        delivered.get(Calendar.MONTH) == now.get(Calendar.MONTH)
}

fun isInCurrentYear(timestamp: Timestamp?): Boolean {
    if (timestamp == null) return false

    val delivered = Calendar.getInstance().apply {
        time = timestamp.toDate()
    }
    val now = Calendar.getInstance()

    return delivered.get(Calendar.YEAR) == now.get(Calendar.YEAR)
}

private fun isAfterCutoff(
    timestamp: Timestamp?,
    cutoff: Timestamp?
): Boolean {
    if (cutoff == null) return true
    if (timestamp == null) return false
    return timestamp.toDate().time >= cutoff.toDate().time
}

// Save income independently from the order document.
// The ledger document ID is the order ID, preventing duplicates.
private fun recordDeliveredIncome(
    order: DocumentSnapshot,
    onFailure: (Exception) -> Unit = {}
) {
    val orderRef = order.reference
    val ledgerRef = db.collection(INCOME_LEDGER).document(order.id)

    db.runTransaction { transaction ->
        val latestOrder = transaction.get(orderRef)
        val existingLedger = transaction.get(ledgerRef)

        if (!existingLedger.exists()) {
            val amount = orderAmount(latestOrder)
            val data = hashMapOf<String, Any>(
                "orderId" to order.id,
                "amount" to amount,
                "deliveredAt" to (
                    latestOrder.getTimestamp("deliveredAt")
                        ?: FieldValue.serverTimestamp()
                    )
            )
            transaction.set(ledgerRef, data)
        }

        transaction.update(
            orderRef,
            mapOf(
                "status" to "delivered",
                "deliveredAt" to FieldValue.serverTimestamp()
            )
        )
    }.addOnFailureListener(onFailure)
}

// Backfill old delivered orders without overwriting ledger records.
// For older orders without deliveredAt, the order date is used.
private fun backfillDeliveredIncome(order: DocumentSnapshot) {
    val ledgerRef = db.collection(INCOME_LEDGER).document(order.id)

    db.runTransaction { transaction ->
        val existing = transaction.get(ledgerRef)

        if (!existing.exists()) {
            val data = hashMapOf<String, Any>(
                "orderId" to order.id,
                "amount" to orderAmount(order)
            )

            val date = order.getTimestamp("deliveredAt")
                ?: order.getTimestamp("at")

            if (date != null) {
                data["deliveredAt"] = date
            }

            data["legacy"] = true
            transaction.set(ledgerRef, data)
        }
    }
}

// Delete Firestore documents safely in batches.
// Firestore allows a maximum of 500 writes per batch.
fun deleteOrdersInBatches(
    documents: List<DocumentSnapshot>,
    onSuccess: () -> Unit,
    onFailure: (Exception) -> Unit
) {
    val chunks = documents.chunked(450)

    fun commitChunk(index: Int) {
        if (index >= chunks.size) {
            onSuccess()
            return
        }

        val batch = db.batch()

        chunks[index].forEach { document ->
            batch.delete(document.reference)
        }

        batch.commit()
            .addOnSuccessListener {
                commitChunk(index + 1)
            }
            .addOnFailureListener(onFailure)
    }

    if (documents.isEmpty()) onSuccess() else commitChunk(0)
}

// ---------------------------------------------------------
// LAVENDER COLOUR SYSTEM
// ---------------------------------------------------------

private val Lavender = Color(0xFFB99AE5)
private val Violet = Color(0xFF9368CC)
private val DeepViolet = Color(0xFF65439A)
private val Ink = Color(0xFF30243F)
private val Muted = Color(0xFF786B87)

private val FrostBackground = Color(0xFFECE4F6)
private val FrostWhite = Color(0xDFFFFFFF)
private val FrostLavender = Color(0xBBDCCBF0)
private val FrostBorder = Color(0xDFFFFFFF)

// ---------------------------------------------------------
// ORDER NOTIFICATIONS
// ---------------------------------------------------------

fun alert(c: Context, d: DocumentSnapshot) {
    val monitoringEnabled = c.getSharedPreferences(
        SETTINGS_PREFS,
        Context.MODE_PRIVATE
    ).getBoolean(KEY_MONITORING, true)

    if (!monitoringEnabled) return

    val seen = c.getSharedPreferences("seen", 0)
    if (seen.getBoolean(d.id, false)) return
    seen.edit().putBoolean(d.id, true).apply()

    val nm = c.getSystemService(NotificationManager::class.java)

    nm.createNotificationChannel(
        NotificationChannel(
            NOTIFICATION_CHANNEL,
            "New orders",
            NotificationManager.IMPORTANCE_HIGH
        )
    )

    val open = PendingIntent.getActivity(
        c,
        0,
        Intent(c, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    val wa = PendingIntent.getActivity(
        c,
        d.id.hashCode(),
        waIntent(d),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    val notification = Notification.Builder(c, NOTIFICATION_CHANNEL)
        .setSmallIcon(android.R.drawable.ic_dialog_email)
        .setContentTitle("New COD order  ₹${d.get("total")}")
        .setContentText("${d.getString("name")} • ${d.getString("phone")}")
        .setStyle(Notification.BigTextStyle().bigText(describe(d)))
        .setContentIntent(open)
        .setAutoCancel(true)
        .addAction(
            Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(
                    c,
                    android.R.drawable.ic_menu_send
                ),
                "Send WhatsApp confirmation",
                wa
            ).build()
        )
        .build()

    nm.notify(d.id.hashCode(), notification)
}

// ---------------------------------------------------------
// LIVE FIREBASE ORDER SERVICE
// ---------------------------------------------------------

class OrderService : Service() {
    private var registration: ListenerRegistration? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        val monitoringEnabled = getSharedPreferences(
            SETTINGS_PREFS,
            MODE_PRIVATE
        ).getBoolean(KEY_MONITORING, true)

        if (!monitoringEnabled) {
            registration?.remove()
            registration = null
            stopSelf()
            return START_NOT_STICKY
        }

        val manager = getSystemService(NotificationManager::class.java)

        manager.createNotificationChannel(
            NotificationChannel(
                SERVICE_CHANNEL,
                "Order listening",
                NotificationManager.IMPORTANCE_MIN
            )
        )

        val notification = Notification.Builder(this, SERVICE_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setContentTitle("MV Store is listening for new orders")
            .setContentText("Waiting for new shop orders")
            .build()

        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    1,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(1, notification)
            }
        } catch (e: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (FirebaseAuth.getInstance().currentUser == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        registration?.remove()

        registration = db.collection("orders")
            .whereEqualTo("status", "new")
            .addSnapshotListener { snapshot, _ ->
                snapshot?.documents?.forEach {
                    alert(this, it)
                }
            }

        return START_STICKY
    }

    override fun onDestroy() {
        registration?.remove()
        registration = null
        super.onDestroy()
    }
}

// ---------------------------------------------------------
// BACKGROUND BACKUP CHECKER
// ---------------------------------------------------------

class PollWorker(
    context: Context,
    parameters: WorkerParameters
) : Worker(context, parameters) {
    override fun doWork(): Result {
        val monitoringEnabled = applicationContext
            .getSharedPreferences(
                SETTINGS_PREFS,
                Context.MODE_PRIVATE
            )
            .getBoolean(KEY_MONITORING, true)

        if (!monitoringEnabled) return Result.success()

        if (FirebaseAuth.getInstance().currentUser == null) {
            return Result.success()
        }

        return try {
            val result = Tasks.await(
                db.collection("orders")
                    .whereEqualTo("status", "new")
                    .get()
            )

            result.documents.forEach {
                alert(applicationContext, it)
            }

            Result.success()
        } catch (e: Exception) {
            Result.retry()
        }
    }
}

// ---------------------------------------------------------
// RESTART ORDER SERVICE AFTER DEVICE REBOOT
// ---------------------------------------------------------

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        val monitoringEnabled = context.getSharedPreferences(
            SETTINGS_PREFS,
            Context.MODE_PRIVATE
        ).getBoolean(KEY_MONITORING, true)

        if (
            monitoringEnabled &&
            FirebaseAuth.getInstance().currentUser != null
        ) {
            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(
                        Intent(context, OrderService::class.java)
                    )
                } else {
                    context.startService(
                        Intent(context, OrderService::class.java)
                    )
                }
            } catch (_: Exception) {
            }
        }
    }
}

// ---------------------------------------------------------
// MAIN ACTIVITY
// ---------------------------------------------------------

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        actionBar?.hide()
        WindowCompat.setDecorFitsSystemWindows(window, false)

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                1
            )
        }

        setContent {
            MVStoreApp(this)
        }
    }
}

// ---------------------------------------------------------
// APP ROOT
// ---------------------------------------------------------

@Composable
fun MVStoreApp(activity: MainActivity) {
    var user by remember {
        mutableStateOf(FirebaseAuth.getInstance().currentUser)
    }

    val preferences = remember {
        activity.getSharedPreferences(
            SETTINGS_PREFS,
            Context.MODE_PRIVATE
        )
    }

    val systemDarkMode = isSystemInDarkTheme()

    var darkMode by remember {
        mutableStateOf(
            preferences.getBoolean(KEY_DARK_MODE, systemDarkMode)
        )
    }

    var monitoringEnabled by remember {
        mutableStateOf(
            preferences.getBoolean(KEY_MONITORING, true)
        )
    }

    val onDarkModeChange: (Boolean) -> Unit = { enabled ->
        darkMode = enabled
        preferences.edit().putBoolean(KEY_DARK_MODE, enabled).apply()
    }

    val onMonitoringChange: (Boolean) -> Unit = { enabled ->
        monitoringEnabled = enabled
        preferences.edit().putBoolean(KEY_MONITORING, enabled).apply()
    }

    DisposableEffect(Unit) {
        val listener = FirebaseAuth.AuthStateListener {
            user = it.currentUser
        }

        FirebaseAuth.getInstance().addAuthStateListener(listener)

        onDispose {
            FirebaseAuth.getInstance().removeAuthStateListener(listener)
        }
    }

    val pageBackground =
        if (darkMode) Color(0xFF21182C) else FrostBackground

    val colors = if (darkMode) {
        darkColorScheme(
            primary = Lavender,
            onPrimary = Ink,
            secondary = Violet,
            background = pageBackground,
            surface = Color(0xFF30243B),
            onSurface = Color(0xFFF8F1FF)
        )
    } else {
        lightColorScheme(
            primary = Violet,
            onPrimary = Color.White,
            secondary = Lavender,
            background = pageBackground,
            surface = Color(0xFFF7F1FC),
            onSurface = Ink
        )
    }

    MaterialTheme(colorScheme = colors) {
        LiquidBackground(darkMode) {
            if (user == null) {
                LoginScreen(darkMode)
            } else {
                OrdersScreen(
                    activity = activity,
                    dark = darkMode,
                    monitoringEnabled = monitoringEnabled,
                    onDarkModeChange = onDarkModeChange,
                    onMonitoringChange = onMonitoringChange
                )
            }
        }
    }
}

// ---------------------------------------------------------
// LIQUID FROST BACKGROUND
// ---------------------------------------------------------

@Composable
fun LiquidBackground(
    dark: Boolean,
    content: @Composable BoxScope.() -> Unit
) {
    val background = if (dark) {
        Brush.linearGradient(
            listOf(
                Color(0xFF21182C),
                Color(0xFF332441),
                Color(0xFF292039),
                Color(0xFF49315D)
            )
        )
    } else {
        Brush.linearGradient(
            listOf(
                Color(0xFFE9DFF4),
                Color(0xFFF4EFFA),
                Color(0xFFE9DDF5),
                Color(0xFFD8C5ED)
            )
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(background)
    ) {
        Box(
            modifier = Modifier
                .offset(x = (-100).dp, y = 100.dp)
                .size(270.dp)
                .blur(85.dp)
                .background(
                    Color(0xFFB58AD9).copy(
                        alpha = if (dark) 0.18f else 0.28f
                    ),
                    CircleShape
                )
        )

        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .offset(x = 90.dp, y = 65.dp)
                .size(300.dp)
                .blur(95.dp)
                .background(
                    Color(0xFF9870C9).copy(
                        alpha = if (dark) 0.22f else 0.25f
                    ),
                    CircleShape
                )
        )

        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .offset(x = 100.dp, y = 330.dp)
                .size(180.dp)
                .blur(75.dp)
                .background(
                    Color(0xFFE4BFEA).copy(
                        alpha = if (dark) 0.10f else 0.22f
                    ),
                    CircleShape
                )
        )

        content()
    }
}

// ---------------------------------------------------------
// FROSTED GLASS PANEL
// ---------------------------------------------------------

@Composable
fun GlassPanel(
    modifier: Modifier = Modifier,
    dark: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    val glassBrush = if (dark) {
        Brush.linearGradient(
            listOf(
                Color(0xB83F334C),
                Color(0xA82F263A),
                Color(0xB8493859),
                Color(0x983A2C4A)
            )
        )
    } else {
        Brush.linearGradient(
            listOf(
                Color(0xDFFFFFFF),
                Color(0xC9EDE3F7),
                Color(0xDFFFFFFF),
                Color(0xB8DCCBEF)
            )
        )
    }

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(29.dp))
            .background(glassBrush)
            .border(
                width = 1.3.dp,
                brush = Brush.linearGradient(
                    listOf(
                        Color.White.copy(alpha = 0.95f),
                        Color.White.copy(alpha = 0.42f),
                        Color(0xFFBFA5DB).copy(alpha = 0.48f),
                        Color.White.copy(alpha = 0.80f)
                    )
                ),
                shape = RoundedCornerShape(29.dp)
            )
            .padding(17.dp),
        content = content
    )
}

// ---------------------------------------------------------
// GLASS TEXT FIELD
// ---------------------------------------------------------

@Composable
fun FrostTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    dark: Boolean,
    modifier: Modifier = Modifier,
    password: Boolean = false
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.fillMaxWidth(),
        singleLine = true,
        label = { Text(label) },
        visualTransformation = if (password) {
            PasswordVisualTransformation()
        } else {
            androidx.compose.ui.text.input.VisualTransformation.None
        },
        shape = RoundedCornerShape(19.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Violet,
            unfocusedBorderColor = if (dark) {
                Color.White.copy(alpha = 0.42f)
            } else {
                DeepViolet.copy(alpha = 0.42f)
            },
            focusedLabelColor = Lavender,
            cursorColor = Violet,
            focusedTextColor = if (dark) Color.White else Ink,
            unfocusedTextColor = if (dark) Color.White else Ink,
            focusedContainerColor = Color.White.copy(alpha = 0.09f),
            unfocusedContainerColor = Color.White.copy(alpha = 0.12f)
        )
    )
}

// ---------------------------------------------------------
// LIQUID GLASS BUTTON
// ---------------------------------------------------------

@Composable
fun LiquidButton(
    text: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .background(
                Brush.verticalGradient(
                    listOf(
                        Color(0xFFC6A8EA),
                        Color(0xFF9D78D1),
                        Color(0xFF7650B1)
                    )
                )
            )
            .border(
                1.dp,
                Color.White.copy(alpha = 0.88f),
                RoundedCornerShape(20.dp)
            )
            .clickable(onClick = onClick)
            .padding(vertical = 14.dp, horizontal = 18.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = Color.White,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

// ---------------------------------------------------------
// SHOP LOGO
// ---------------------------------------------------------

@Composable
fun ShopLogo(
    size: Dp,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(
                Brush.linearGradient(
                    listOf(
                        Color.White,
                        Color(0xFFEADCF8),
                        Color(0xFFC5A8E8)
                    )
                )
            )
            .border(
                1.8.dp,
                Color.White.copy(alpha = 0.95f),
                CircleShape
            ),
        contentAlignment = Alignment.Center
    ) {
        Image(
            painter = painterResource(id = R.drawable.logo),
            contentDescription = "MV Handmades logo",
            modifier = Modifier
                .fillMaxSize()
                .clip(CircleShape),
            contentScale = ContentScale.Crop
        )
    }
}

// ---------------------------------------------------------
// LOGIN SCREEN
// ---------------------------------------------------------

@Composable
fun LoginScreen(dark: Boolean) {
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 22.dp),
        contentAlignment = Alignment.Center
    ) {
        GlassPanel(
            modifier = Modifier.fillMaxWidth(),
            dark = dark
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                ShopLogo(size = 124.dp)
                Spacer(Modifier.height(18.dp))

                Text(
                    "MV Handmades",
                    fontSize = 28.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (dark) Color.White else Ink
                )

                Text(
                    "Handcrafted with love.",
                    color = if (dark) Color(0xFFC6B6D4) else Muted,
                    fontSize = 14.sp
                )
            }

            Spacer(Modifier.height(30.dp))

            Text(
                "Welcome back",
                fontSize = 23.sp,
                fontWeight = FontWeight.Bold,
                color = if (dark) Color.White else Ink
            )

            Spacer(Modifier.height(5.dp))

            Text(
                "Sign in to manage your shop orders.",
                color = if (dark) Color(0xFFC6B6D4) else Muted,
                fontSize = 14.sp
            )

            Spacer(Modifier.height(22.dp))

            FrostTextField(
                value = email,
                onValueChange = { email = it },
                label = "Owner email",
                dark = dark
            )

            Spacer(Modifier.height(13.dp))

            FrostTextField(
                value = password,
                onValueChange = { password = it },
                label = "Password",
                dark = dark,
                password = true
            )

            if (error.isNotBlank()) {
                Spacer(Modifier.height(12.dp))
                Text(error, color = Color(0xFFB3261E), fontSize = 13.sp)
            }

            Spacer(Modifier.height(21.dp))

            LiquidButton(
                text = if (loading) "Signing in..." else "Sign in",
                modifier = Modifier.fillMaxWidth()
            ) {
                if (loading) return@LiquidButton

                if (email.isBlank() || password.isBlank()) {
                    error = "Please enter your email and password."
                } else {
                    loading = true
                    error = ""

                    FirebaseAuth.getInstance()
                        .signInWithEmailAndPassword(email.trim(), password)
                        .addOnSuccessListener {
                            loading = false
                        }
                        .addOnFailureListener {
                            loading = false
                            error = "Sign-in failed. Check your email and password."
                        }
                }
            }
        }
    }
}

// ---------------------------------------------------------
// ORDERS DASHBOARD
// ---------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OrdersScreen(
    activity: MainActivity,
    dark: Boolean,
    monitoringEnabled: Boolean,
    onDarkModeChange: (Boolean) -> Unit,
    onMonitoringChange: (Boolean) -> Unit
) {
    val context = activity

    var orders by remember {
        mutableStateOf<List<DocumentSnapshot>>(emptyList())
    }

    // The Home destination always opens on the Orders dashboard.
    var selectedSection by remember { mutableStateOf("Home") }
    var selectedTab by remember { mutableStateOf("Active") }
    var search by remember { mutableStateOf("") }
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    var selectedOrder by remember { mutableStateOf<DocumentSnapshot?>(null) }
    var deleteOrder by remember { mutableStateOf<DocumentSnapshot?>(null) }
    var showTips by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf("") }

    DisposableEffect(Unit) {
        val registration = db.collection("orders")
            .orderBy("at", Query.Direction.DESCENDING)
            .addSnapshotListener { snapshot, exception ->
                if (exception != null) {
                    error = exception.localizedMessage ?: "Unable to load orders."
                    loading = false
                } else {
                    orders = snapshot?.documents ?: emptyList()
                    loading = false
                    error = ""
                }
            }

        onDispose { registration.remove() }
    }

    // Start or stop background monitoring.
    LaunchedEffect(monitoringEnabled) {
        if (!monitoringEnabled) {
            context.stopService(Intent(context, OrderService::class.java))
            WorkManager.getInstance(context).cancelUniqueWork("poll")
            return@LaunchedEffect
        }

        try {
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(
                    Intent(context, OrderService::class.java)
                )
            } else {
                context.startService(Intent(context, OrderService::class.java))
            }

            val constraints = WorkConstraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val workRequest = PeriodicWorkRequestBuilder<PollWorker>(
                15,
                TimeUnit.MINUTES
            )
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "poll",
                ExistingPeriodicWorkPolicy.KEEP,
                workRequest
            )
        } catch (_: Exception) {
        }
    }

    val archivedCount = orders.count {
        it.getBoolean("archived") == true
    }
    val activeCount = orders.size - archivedCount

    val visibleOrders = orders.filter { order ->
        val archived = order.getBoolean("archived") == true

        val matchesTab = if (selectedTab == "Active") {
            !archived
        } else {
            archived
        }

        val q = search.trim().lowercase()

        val matchesSearch = q.isBlank() ||
            order.id.lowercase().contains(q) ||
            (order.getString("name") ?: "").lowercase().contains(q) ||
            (order.getString("phone") ?: "").contains(q)

        matchesTab && matchesSearch
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = true,
        drawerContent = {
            ModalDrawerSheet(
                drawerContainerColor = if (dark) Color(0xFF30243B) else Color(0xFFF2EAF9),
                drawerContentColor = if (dark) Color.White else Ink
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 18.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ShopLogo(size = 52.dp)
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(
                                "MV Store",
                                fontSize = 21.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (dark) Color.White else Ink
                            )
                            Text(
                                "Business workspace",
                                fontSize = 11.sp,
                                color = if (dark) Color(0xFFC6B6D4) else Muted
                            )
                        }
                    }
                    Spacer(Modifier.height(22.dp))
                    Text(
                        "MAIN",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (dark) Color(0xFFC6B6D4) else Muted,
                        modifier = Modifier.padding(start = 12.dp, bottom = 7.dp)
                    )
                    MVStoreDrawerItem("🏠", "Home · Orders", selectedSection == "Home", dark) {
                        selectedSection = "Home"
                        selectedTab = "Active"
                        scope.launch { drawerState.close() }
                    }
                    MVStoreDrawerItem("💰", "Income & History", selectedSection == "Income", dark) {
                        selectedSection = "Income"
                        scope.launch { drawerState.close() }
                    }
                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 12.dp),
                        color = Color(0xFFBCA6D1).copy(alpha = 0.45f)
                    )
                    Text(
                        "BUSINESS SUITE",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (dark) Color(0xFFC6B6D4) else Muted,
                        modifier = Modifier.padding(start = 12.dp, bottom = 7.dp)
                    )
                    MVStoreDrawerItem("📊", "Finance & Expenses", selectedSection == "Finance", dark) {
                        selectedSection = "Finance"
                        scope.launch { drawerState.close() }
                    }
                    MVStoreDrawerItem("📈", "Analytics · Profit/Loss", selectedSection == "Analytics", dark) {
                        selectedSection = "Analytics"
                        scope.launch { drawerState.close() }
                    }
                    MVStoreDrawerItem("🎯", "Goals & Forecasts", selectedSection == "Goals", dark) {
                        selectedSection = "Goals"
                        scope.launch { drawerState.close() }
                    }
                    MVStoreDrawerItem("📝", "Notepad", selectedSection == "Notepad", dark) {
                        selectedSection = "Notepad"
                        scope.launch { drawerState.close() }
                    }
                    MVStoreDrawerItem("🧮", "Calculator", selectedSection == "Calculator", dark) {
                        selectedSection = "Calculator"
                        scope.launch { drawerState.close() }
                    }
                    Spacer(Modifier.height(12.dp))
                    HorizontalDivider(color = Color(0xFFBCA6D1).copy(alpha = 0.45f))
                    MVStoreDrawerItem("⚙️", "Settings", false, dark) {
                        showSettings = true
                        scope.launch { drawerState.close() }
                    }
                    Text(
                        "MV Handmades · Owner app",
                        fontSize = 10.sp,
                        color = if (dark) Color(0xFFC6B6D4) else Muted,
                        modifier = Modifier.padding(start = 12.dp, top = 8.dp, bottom = 12.dp)
                    )
                }
            }
        }
    ) {
      if (selectedSection == "Home" || selectedSection == "Income" || selectedSection == "Finance" || selectedSection == "Analytics" || selectedSection == "Goals") {
       Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
       ) {
        // COMPACT HEADER

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = { scope.launch { drawerState.open() } },
                modifier = Modifier.size(42.dp)
            ) {
                Text("☰", fontSize = 25.sp, color = if (dark) Color.White else DeepViolet)
            }
            Spacer(Modifier.width(5.dp))
            ShopLogo(size = 38.dp)
            Spacer(Modifier.width(8.dp))

            Column(Modifier.weight(1f)) {
                Text(
                    "MV Handmades",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (dark) Color.White else Ink,
                    maxLines = 1
                )

                Text(
                    "Owner dashboard",
                    fontSize = 10.sp,
                    color = if (dark) Color(0xFFC6B6D4) else Muted
                )
            }

            TextButton(
                onClick = { showTips = true },
                contentPadding = PaddingValues(horizontal = 3.dp, vertical = 3.dp)
            ) {
                Text(
                    "Help",
                    color = if (dark) Color(0xFFDCC5F5) else DeepViolet,
                    fontSize = 11.sp
                )
            }

            TextButton(
                onClick = {
                    FirebaseAuth.getInstance().signOut()
                    context.stopService(Intent(context, OrderService::class.java))
                    WorkManager.getInstance(context).cancelUniqueWork("poll")
                },
                contentPadding = PaddingValues(horizontal = 5.dp, vertical = 3.dp)
            ) {
                Text(
                    "Exit",
                    color = if (dark) Color(0xFFDCC5F5) else DeepViolet,
                    fontSize = 11.sp
                )
            }
        }

        // OVERVIEW AND SEARCH: HOME ONLY

        if (selectedSection == "Home") {
            GlassPanel(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp),
                dark = dark
            ) {
                Text(
                    "Your shop overview",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (dark) Color.White else Ink
                )

                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    StatTile("Active", activeCount.toString(), Modifier.weight(1f), dark)
                    StatTile("Archived", archivedCount.toString(), Modifier.weight(1f), dark)
                    StatTile("Total", orders.size.toString(), Modifier.weight(1f), dark)
                }
            }

            Spacer(Modifier.height(9.dp))

            OutlinedTextField(
                value = search,
                onValueChange = { search = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp),
                singleLine = true,
                placeholder = {
                    Text(
                        "Search customer, phone or order ID",
                        color = if (dark) Color(0xFFD1C2DE) else Muted,
                        fontSize = 13.sp
                    )
                },
                shape = RoundedCornerShape(20.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Lavender,
                    unfocusedBorderColor = if (dark) {
                        Color.White.copy(alpha = 0.75f)
                    } else {
                        DeepViolet.copy(alpha = 0.55f)
                    },
                    focusedContainerColor = Color.White.copy(alpha = 0.20f),
                    unfocusedContainerColor = Color.White.copy(alpha = 0.18f),
                    focusedTextColor = if (dark) Color.White else Ink,
                    unfocusedTextColor = if (dark) Color.White else Ink
                )
            )
        }

        // ORDER FILTERS — kept inside Home only.
        if (selectedSection == "Home") {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            DashboardTab(
                text = "Active ($activeCount)",
                selected = selectedTab == "Active",
                dark = dark,
                onClick = { selectedTab = "Active" }
            )

            Spacer(Modifier.width(5.dp))

            DashboardTab(
                text = "Archived ($archivedCount)",
                selected = selectedTab == "Archived",
                dark = dark,
                onClick = { selectedTab = "Archived" }
            )

            Spacer(Modifier.width(5.dp))

            Spacer(Modifier.weight(1f))
        }
        }

        if (error.isNotBlank()) {
            Text(
                error,
                color = Color(0xFFB3261E),
                modifier = Modifier.padding(12.dp),
                fontSize = 12.sp
            )
        }

        // TAB CONTENT

        when {
            loading -> {
                Box(
                    Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(color = Violet)
                }
            }

            selectedSection == "Income" -> {
                IncomeScreen(orders = orders, dark = dark)
            }

            selectedSection == "Finance" -> {
                FinanceScreen(
                    orders = orders,
                    dark = dark,
                    onOpenAnalytics = { selectedSection = "Analytics" },
                    onMenu = { scope.launch { drawerState.open() } }
                )
            }

            selectedSection == "Goals" -> {
                GoalsForecastScreen(
                    dark = dark,
                    onMenu = { scope.launch { drawerState.open() } }
                )
            }

            selectedSection == "Analytics" -> {
                AnalyticsScreen(
                    dark = dark,
                    onMenu = { scope.launch { drawerState.open() } }
                )
            }

            selectedSection == "Notepad" -> {
                NotepadScreen(dark = dark, onMenu = { scope.launch { drawerState.open() } })
            }

            selectedSection == "Calculator" -> {
                CalculatorScreen(dark = dark, onMenu = { scope.launch { drawerState.open() } })
            }

            selectedSection != "Home" -> {
                BusinessModuleComingSoon(
                    section = selectedSection,
                    dark = dark,
                    onOpenMenu = { scope.launch { drawerState.open() } }
                )
            }

            visibleOrders.isEmpty() -> {
                // Compact empty state: no longer fills the entire remaining screen.
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    contentAlignment = Alignment.TopCenter
                ) {
                    GlassPanel(
                        modifier = Modifier.fillMaxWidth(),
                        dark = dark
                    ) {
                        Text(
                            if (selectedTab == "Active") {
                                "No active orders yet 🌸"
                            } else {
                                "No archived orders."
                            },
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (dark) Color.White else Ink
                        )

                        Spacer(Modifier.height(5.dp))

                        Text(
                            "Your orders will appear here.",
                            color = if (dark) Color(0xFFC6B6D4) else Muted
                        )
                    }
                }
            }

            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = 14.dp,
                        end = 14.dp,
                        bottom = 24.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(11.dp)
                ) {
                    items(
                        items = visibleOrders,
                        key = { it.id }
                    ) { order ->
                        OrderCard(
                            order = order,
                            archived = selectedTab == "Archived",
                            dark = dark,
                            onClick = { selectedOrder = order },
                            onArchive = {
                                order.reference.update("archived", true)
                            },
                            onRestore = {
                                order.reference.update("archived", false)
                            },
                            onDelete = { deleteOrder = order }
                        )
                    }
                }
            }
        }
       }
      } else {
        BusinessModuleComingSoon(
            section = selectedSection,
            dark = dark,
            onOpenMenu = { scope.launch { drawerState.open() } }
        )
      }
    }

    // SETTINGS DIALOG

    if (showSettings) {
        AlertDialog(
            onDismissRequest = { showSettings = false },
            containerColor = if (dark) Color(0xFF392D45) else Color(0xFFF0E7F8),
            title = {
                Text(
                    "MV Store Settings",
                    color = if (dark) Color.White else Ink,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Dark Mode",
                                color = if (dark) Color.White else Ink,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                "Use the dark lavender appearance.",
                                color = if (dark) Color(0xFFC6B6D4) else Muted,
                                fontSize = 12.sp
                            )
                        }
                        Switch(
                            checked = dark,
                            onCheckedChange = onDarkModeChange
                        )
                    }

                    HorizontalDivider(
                        color = Color(0xFFBCA6D1).copy(alpha = 0.55f)
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Automatic Order Monitoring",
                                color = if (dark) Color.White else Ink,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                if (monitoringEnabled) {
                                    "Background order alerts are enabled."
                                } else {
                                    "Background order alerts are paused."
                                },
                                color = if (dark) Color(0xFFC6B6D4) else Muted,
                                fontSize = 12.sp
                            )
                        }
                        Switch(
                            checked = monitoringEnabled,
                            onCheckedChange = onMonitoringChange
                        )
                    }

                    Text(
                        "Turning off monitoring pauses background order notifications. " +
                            "Orders will still appear on the dashboard while you are signed in.",
                        color = if (dark) Color(0xFFC6B6D4) else Muted,
                        fontSize = 12.sp
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showSettings = false }) {
                    Text(
                        "Done",
                        color = if (dark) Color(0xFFDCC5F5) else DeepViolet
                    )
                }
            }
        )
    }

    // ORDER MANAGEMENT DIALOG

    selectedOrder?.let { order ->
        OrderActionsDialog(
            order = order,
            archived = order.getBoolean("archived") == true,
            dark = dark,
            onDismiss = { selectedOrder = null },
            onStatus = { status ->
                if (status == "delivered") {
                    recordDeliveredIncome(order) {
                        error = "Could not save delivered income. Please try again."
                    }
                } else {
                    order.reference.update("status", status)
                        .addOnFailureListener {
                            error = "Could not update order status."
                        }
                }
                selectedOrder = null
            },
            onArchive = {
                order.reference.update("archived", true)
                selectedOrder = null
            },
            onRestore = {
                order.reference.update("archived", false)
                selectedOrder = null
            },
            onDelete = {
                deleteOrder = order
                selectedOrder = null
            },
            onCall = {
                val intent = Intent(
                    Intent.ACTION_DIAL,
                    Uri.parse(
                        "tel:" + Uri.encode(order.getString("phone") ?: "")
                    )
                )
                context.startActivity(intent)
            },
            onWhatsApp = {
                context.startActivity(waIntent(order))
            }
        )
    }

    // PERMANENT DELETE CONFIRMATION

    deleteOrder?.let { order ->
        AlertDialog(
            onDismissRequest = { deleteOrder = null },
            title = { Text("Permanently delete order?") },
            text = {
                Text(
                    "Order #${order.id.take(6).uppercase()} will be deleted " +
                        "from Firebase. This cannot be undone."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        order.reference.delete()
                            .addOnFailureListener {
                                error = "Could not delete this order. Please try again."
                            }
                        deleteOrder = null
                    }
                ) {
                    Text(
                        "Delete permanently",
                        color = Color(0xFFB3261E)
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteOrder = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    // NOTIFICATION HELP

    if (showTips) {
        val manufacturer = Build.MANUFACTURER.lowercase()

        val how = when {
            "realme" in manufacturer || "oppo" in manufacturer ->
                "Realme: Settings > Apps > App management > MV Store. " +
                    "Allow Auto-launch and background activity. Lock MV Store in Recent apps."

            "samsung" in manufacturer ->
                "Samsung: Settings > Battery > Background usage limits. " +
                    "Add MV Store to Never sleeping apps."

            else ->
                "Allow notifications and unrestricted battery use for MV Store."
        }

        AlertDialog(
            onDismissRequest = { showTips = false },
            title = { Text("Keep order alerts reliable") },
            text = { Text(how) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showTips = false
                        context.startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                                .setData(Uri.parse("package:${context.packageName}"))
                        )
                    }
                ) {
                    Text("Open app settings")
                }
            },
            dismissButton = {
                TextButton(onClick = { showTips = false }) {
                    Text("Later")
                }
            }
        )
    }
}

// ---------------------------------------------------------
// BUSINESS SUITE NAVIGATION COMPONENTS
// ---------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MVStoreDrawerItem(
    emoji: String,
    label: String,
    selected: Boolean,
    dark: Boolean,
    onClick: () -> Unit
) {
    NavigationDrawerItem(
        label = {
            Text(
                label,
                fontSize = 13.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
            )
        },
        icon = { Text(emoji, fontSize = 18.sp) },
        selected = selected,
        onClick = onClick,
        modifier = Modifier.padding(vertical = 2.dp),
        shape = RoundedCornerShape(16.dp),
        colors = NavigationDrawerItemDefaults.colors(
            selectedContainerColor = if (dark) Color(0xFF59416F) else Color(0xFFDCC9F0),
            unselectedContainerColor = Color.Transparent,
            selectedTextColor = if (dark) Color.White else DeepViolet,
            unselectedTextColor = if (dark) Color(0xFFF3EAFB) else Ink,
            selectedIconColor = if (dark) Color.White else DeepViolet,
            unselectedIconColor = if (dark) Color(0xFFF3EAFB) else Ink
        )
    )
}

@Composable
private fun BusinessModuleComingSoon(
    section: String,
    dark: Boolean,
    onOpenMenu: () -> Unit
) {
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onOpenMenu, modifier = Modifier.size(42.dp)) { Text("☰", fontSize = 25.sp, color = if (dark) Color.White else DeepViolet) }
            Text(section, fontSize = 19.sp, fontWeight = FontWeight.Bold, color = if (dark) Color.White else Ink)
        }
        Box(Modifier.fillMaxSize().padding(18.dp), contentAlignment = Alignment.Center) {
            GlassPanel(Modifier.fillMaxWidth(), dark = dark) {
                Text(section, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = if (dark) Color.White else Ink)
                Text("This section is not implemented in this version yet.", color = if (dark) Color.LightGray else Muted)
            }
        }
    }
}

// ---------------------------------------------------------
// GOALS & FORECASTS
// ---------------------------------------------------------

private data class BusinessGoal(
    val id: String,
    val title: String,
    val target: Double,
    val saved: Double,
    val dueDate: String,
    val createdAt: Long
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GoalsForecastScreen(dark: Boolean, onMenu: () -> Unit) {
    val goalCollection = remember { db.collection("business_goals") }
    var goals by remember { mutableStateOf<List<BusinessGoal>>(emptyList()) }
    var ledger by remember { mutableStateOf<List<DocumentSnapshot>>(emptyList()) }
    var finance by remember { mutableStateOf<List<DocumentSnapshot>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf("") }
    var editingId by remember { mutableStateOf<String?>(null) }
    var title by remember { mutableStateOf("") }
    var targetText by remember { mutableStateOf("") }
    var savedText by remember { mutableStateOf("0") }
    var dueDate by remember { mutableStateOf("") }
    var showEditor by remember { mutableStateOf(false) }
    var deletingId by remember { mutableStateOf<String?>(null) }
    val ink = if (dark) Color.White else Ink
    val muted = if (dark) Color.LightGray else Muted

    DisposableEffect(Unit) {
        val a = goalCollection.addSnapshotListener { snap, err ->
            if (err != null) message = "Could not load goals: ${err.localizedMessage}"
            else goals = snap?.documents.orEmpty().mapNotNull { d ->
                val target = (d.get("target") as? Number)?.toDouble() ?: return@mapNotNull null
                BusinessGoal(d.id, d.getString("title") ?: "Untitled goal", target,
                    (d.get("saved") as? Number)?.toDouble() ?: 0.0,
                    d.getString("dueDate") ?: "", (d.getLong("createdAt") ?: 0L))
            }.sortedByDescending { it.createdAt }
        }
        val b = db.collection("income_ledger").addSnapshotListener { snap, _ -> ledger = snap?.documents.orEmpty(); loading = false }
        val c = db.collection("finance_entries").addSnapshotListener { snap, _ -> finance = snap?.documents.orEmpty() }
        onDispose { a.remove(); b.remove(); c.remove() }
    }

    val now = Calendar.getInstance()
    val currentMonth = now.get(Calendar.MONTH)
    val currentYear = now.get(Calendar.YEAR)
    fun monthKey(ts: Timestamp?): Pair<Int, Int>? {
        if (ts == null) return null
        val cal = Calendar.getInstance().apply { time = ts.toDate() }
        return cal.get(Calendar.YEAR) to cal.get(Calendar.MONTH)
    }
    val monthlyIncome = ledger.filter { monthKey(it.getTimestamp("deliveredAt")) == (currentYear to currentMonth) }
        .sumOf { (it.get("amount") as? Number)?.toDouble() ?: 0.0 }
    val monthlyExpense = finance.filter { it.getString("kind") == "expense" && monthKey(it.getTimestamp("date")) == (currentYear to currentMonth) }
        .sumOf { (it.get("amount") as? Number)?.toDouble() ?: 0.0 }
    val monthlyNet = monthlyIncome - monthlyExpense
    val monthTotals = (0..2).map { offset ->
        val cal = Calendar.getInstance().apply { add(Calendar.MONTH, -offset) }
        val key = cal.get(Calendar.YEAR) to cal.get(Calendar.MONTH)
        val inc = ledger.filter { monthKey(it.getTimestamp("deliveredAt")) == key }
            .sumOf { (it.get("amount") as? Number)?.toDouble() ?: 0.0 }
        val exp = finance.filter { it.getString("kind") == "expense" && monthKey(it.getTimestamp("date")) == key }
            .sumOf { (it.get("amount") as? Number)?.toDouble() ?: 0.0 }
        inc - exp
    }
    val forecast = monthTotals.average().coerceAtLeast(0.0)

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onMenu, modifier = Modifier.size(42.dp)) { Text("☰", fontSize = 25.sp, color = if (dark) Color.White else DeepViolet) }
            Text("Goals & Forecasts", fontSize = 19.sp, fontWeight = FontWeight.Bold, color = ink)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { editingId = null; title = ""; targetText = ""; savedText = "0"; dueDate = ""; showEditor = true }) { Text("+ Goal", color = Violet) }
        }
        LazyColumn(contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                GlassPanel(Modifier.fillMaxWidth(), dark = dark) {
                    Text("THIS MONTH", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = muted)
                    Text(formatMoney(monthlyNet), fontSize = 27.sp, fontWeight = FontWeight.Bold, color = if (monthlyNet >= 0) (if (dark) Color(0xFFB9E8CE) else Color(0xFF287A55)) else Color(0xFFE58A9A))
                    Text("Delivered income ${formatMoney(monthlyIncome)}  ·  Expenses ${formatMoney(monthlyExpense)}", fontSize = 11.sp, color = muted)
                }
            }
            item {
                GlassPanel(Modifier.fillMaxWidth(), dark = dark) {
                    Text("MONTHLY FORECAST", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = muted)
                    Text(formatMoney(forecast), fontSize = 25.sp, fontWeight = FontWeight.Bold, color = ink)
                    Text("Estimated monthly net based on the latest 3 calendar months of delivered income minus recorded expenses. This is an estimate, not guaranteed income.", fontSize = 11.sp, color = muted)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Text("Next 3 months", color = muted, fontSize = 12.sp)
                        Text(formatMoney(forecast * 3), color = ink, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            item { Text("YOUR GOALS", fontWeight = FontWeight.Bold, color = ink, modifier = Modifier.padding(top = 3.dp)) }
            if (loading) item { Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Violet) } }
            if (!loading && goals.isEmpty()) item {
                GlassPanel(Modifier.fillMaxWidth(), dark = dark) { Text("No goals yet", fontWeight = FontWeight.Bold, color = ink); Text("Create a savings, sales or business target to track your progress.", color = muted, fontSize = 12.sp) }
            }
            items(goals, key = { it.id }) { goal ->
                val progress = if (goal.target > 0) (goal.saved / goal.target).coerceIn(0.0, 1.0).toFloat() else 0f
                GlassPanel(Modifier.fillMaxWidth(), dark = dark) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(goal.title, fontWeight = FontWeight.Bold, color = ink)
                            Text("${formatMoney(goal.saved)} of ${formatMoney(goal.target)}", fontSize = 12.sp, color = muted)
                        }
                        Text("${(progress * 100).toInt()}%", fontWeight = FontWeight.Bold, color = Violet)
                    }
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().height(8.dp).clip(CircleShape), color = Violet, trackColor = if (dark) Color(0xFF51445D) else Color(0xFFE5D9F1))
                    if (goal.dueDate.isNotBlank()) Text("Target date: ${goal.dueDate}", fontSize = 11.sp, color = muted, modifier = Modifier.padding(top = 6.dp))
                    Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                        TextButton(onClick = { editingId = goal.id; title = goal.title; targetText = goal.target.toString(); savedText = goal.saved.toString(); dueDate = goal.dueDate; showEditor = true }) { Text("Edit") }
                        TextButton(onClick = { deletingId = goal.id }) { Text("Delete", color = Color(0xFFCF6679)) }
                    }
                }
            }
            if (message.isNotBlank()) item { Text(message, color = muted, fontSize = 11.sp) }
        }
    }

    if (showEditor) AlertDialog(
        onDismissRequest = { showEditor = false },
        title = { Text(if (editingId == null) "Create goal" else "Edit goal") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("Goal name") }, singleLine = true)
                OutlinedTextField(value = targetText, onValueChange = { targetText = it }, label = { Text("Target amount (₹)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true)
                OutlinedTextField(value = savedText, onValueChange = { savedText = it }, label = { Text("Current progress (₹)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true)
                OutlinedTextField(value = dueDate, onValueChange = { dueDate = it }, label = { Text("Target date (optional, e.g. 31/03/2027)") }, singleLine = true)
            }
        },
        confirmButton = { TextButton(onClick = {
            val target = targetText.toDoubleOrNull(); val saved = savedText.toDoubleOrNull()
            if (title.isBlank() || target == null || target <= 0 || saved == null || saved < 0) message = "Enter a name, a valid target and non-negative progress."
            else {
                val data = hashMapOf<String, Any>("title" to title.trim(), "target" to target, "saved" to saved, "dueDate" to dueDate.trim(), "updatedAt" to System.currentTimeMillis())
                val task = if (editingId == null) goalCollection.add(data.apply { put("createdAt", System.currentTimeMillis()) }) else goalCollection.document(editingId!!).set(data, SetOptions.merge())
                task.addOnSuccessListener { message = "Goal saved"; showEditor = false }.addOnFailureListener { message = "Save failed: ${it.localizedMessage}" }
            }
        }) { Text("Save") } },
        dismissButton = { TextButton(onClick = { showEditor = false }) { Text("Cancel") } }
    )
    if (deletingId != null) AlertDialog(
        onDismissRequest = { deletingId = null },
        title = { Text("Delete this goal?") },
        text = { Text("This removes the goal and its progress record. It does not change your income or expenses.") },
        confirmButton = { TextButton(onClick = { val id = deletingId!!; goalCollection.document(id).delete().addOnSuccessListener { message = "Goal deleted" }.addOnFailureListener { message = "Delete failed: ${it.localizedMessage}" }; deletingId = null }) { Text("Delete", color = Color(0xFFCF6679)) } },
        dismissButton = { TextButton(onClick = { deletingId = null }) { Text("Cancel") } }
    )
}

@Composable
private fun NotepadScreen(dark: Boolean, onMenu: () -> Unit) {
    var notes by remember { mutableStateOf<List<BusinessNote>>(emptyList()) }
    var search by remember { mutableStateOf("") }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var title by remember { mutableStateOf("") }
    var body by remember { mutableStateOf("") }
    var pinned by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var status by remember { mutableStateOf("") }
    val noteCollection = remember { db.collection("business_notes") }

    DisposableEffect(Unit) {
        val registration = noteCollection.addSnapshotListener { snapshot, error ->
            if (error != null) status = "Could not load notes: ${error.localizedMessage}"
            else notes = snapshot?.documents?.map { doc ->
                BusinessNote(
                    id = doc.id,
                    title = doc.getString("title") ?: "Untitled",
                    body = doc.getString("body") ?: "",
                    pinned = doc.getBoolean("pinned") ?: false,
                    updated = doc.getTimestamp("updatedAt")?.toDate()?.time ?: 0L
                )
            }?.sortedWith(compareByDescending<BusinessNote> { it.pinned }.thenByDescending { it.updated }) ?: emptyList()
            loading = false
        }
        onDispose { registration.remove() }
    }

    // Debounced cloud autosave. A blank new note is not written until content exists.
    LaunchedEffect(selectedId, title, body, pinned) {
        val id = selectedId ?: return@LaunchedEffect
        if (title.isBlank() && body.isBlank()) return@LaunchedEffect
        kotlinx.coroutines.delay(650)
        noteCollection.document(id).set(
            mapOf("title" to title.ifBlank { "Untitled" }, "body" to body,
                "pinned" to pinned, "updatedAt" to Timestamp.now()),
            SetOptions.merge()
        ).addOnFailureListener { status = "Autosave failed: ${it.localizedMessage}" }
    }

    val filtered = notes.filter {
        it.title.contains(search, true) || it.body.contains(search, true)
    }
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onMenu, modifier = Modifier.size(42.dp)) { Text("☰", fontSize = 25.sp, color = if (dark) Color.White else DeepViolet) }
            Text("Notepad", fontSize = 19.sp, fontWeight = FontWeight.Bold, color = if (dark) Color.White else Ink)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = {
                val ref = noteCollection.document()
                selectedId = ref.id; title = ""; body = ""; pinned = false; status = "New note"
            }) { Text("+ New note", color = if (dark) Color(0xFFE2C9FF) else DeepViolet) }
        }
        OutlinedTextField(value = search, onValueChange = { search = it }, modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp), singleLine = true, placeholder = { Text("Search notes") }, shape = RoundedCornerShape(18.dp))
        if (selectedId != null) {
            GlassPanel(Modifier.fillMaxWidth().padding(12.dp), dark = dark) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Edit note", fontWeight = FontWeight.Bold, color = if (dark) Color.White else Ink)
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = { pinned = !pinned }) { Text(if (pinned) "★ Pinned" else "☆ Pin") }
                    TextButton(onClick = { selectedId = null }) { Text("Close") }
                }
                OutlinedTextField(title, { title = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text("Title") })
                OutlinedTextField(body, { body = it }, modifier = Modifier.fillMaxWidth().heightIn(min = 180.dp), label = { Text("Write your note…") })
                Text("Autosaves to your business notes", fontSize = 11.sp, color = if (dark) Color.LightGray else Muted)
                TextButton(onClick = {
                    val id = selectedId ?: return@TextButton
                    noteCollection.document(id).delete().addOnSuccessListener { selectedId = null; status = "Note deleted" }
                        .addOnFailureListener { status = "Delete failed: ${it.localizedMessage}" }
                }) { Text("Delete note", color = Color(0xFFCF6679)) }
            }
        }
        if (status.isNotBlank()) Text(status, modifier = Modifier.padding(horizontal = 16.dp), fontSize = 11.sp, color = if (dark) Color.LightGray else Muted)
        if (loading) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Violet) }
        else if (filtered.isEmpty()) Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { Text("No notes yet. Tap + New note to begin.", color = if (dark) Color.LightGray else Muted) }
        else LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            items(filtered, key = { it.id }) { note ->
                GlassPanel(Modifier.fillMaxWidth(), dark = dark) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text((if (note.pinned) "★  " else "") + note.title, fontWeight = FontWeight.Bold, color = if (dark) Color.White else Ink)
                            Text(note.body.ifBlank { "No additional text" }, maxLines = 2, color = if (dark) Color.LightGray else Muted, fontSize = 12.sp)
                        }
                        TextButton(onClick = { selectedId = note.id; title = note.title; body = note.body; pinned = note.pinned }) { Text("Open") }
                    }
                }
            }
        }
    }
}

private data class BusinessNote(val id: String, val title: String, val body: String, val pinned: Boolean, val updated: Long)

@Composable
private fun CalculatorScreen(dark: Boolean, onMenu: () -> Unit) {
    var expression by remember { mutableStateOf("") }
    var result by remember { mutableStateOf("0") }
    var error by remember { mutableStateOf("") }
    var history by remember { mutableStateOf(listOf<String>()) }
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    val keys = listOf("7", "8", "9", "÷", "4", "5", "6", "×", "1", "2", "3", "−", "0", ".", "%", "+")
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onMenu, modifier = Modifier.size(42.dp)) { Text("☰", fontSize = 25.sp, color = if (dark) Color.White else DeepViolet) }
            Text("Calculator", fontSize = 19.sp, fontWeight = FontWeight.Bold, color = if (dark) Color.White else Ink)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { clipboard.setText(androidx.compose.ui.text.AnnotatedString(result)) }) { Text("Copy") }
        }
        GlassPanel(Modifier.fillMaxWidth().padding(horizontal = 14.dp), dark = dark) {
            Text(expression.ifBlank { "0" }, modifier = Modifier.fillMaxWidth(), fontSize = 20.sp, color = if (dark) Color.LightGray else Muted, textAlign = androidx.compose.ui.text.style.TextAlign.End)
            Text(result, modifier = Modifier.fillMaxWidth(), fontSize = 34.sp, fontWeight = FontWeight.Bold, color = if (dark) Color.White else Ink, textAlign = androidx.compose.ui.text.style.TextAlign.End)
            if (error.isNotBlank()) Text(error, color = Color(0xFFCF6679), fontSize = 12.sp)
        }
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("AC", "⌫", "(", ")").forEach { key ->
                    Button(onClick = { when (key) { "AC" -> { expression = ""; result = "0"; error = "" }; "⌫" -> expression = expression.dropLast(1); else -> expression += key } }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(14.dp), colors = ButtonDefaults.buttonColors(containerColor = if (dark) Color(0xFF59416F) else Color(0xFFDCC9F0))) { Text(key, color = if (dark) Color.White else DeepViolet) }
                }
            }
            keys.chunked(4).forEach { rowKeys -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                rowKeys.forEach { key -> Button(onClick = { expression += when (key) { "÷" -> "/"; "×" -> "*"; "−" -> "-"; else -> key }; error = "" }, modifier = Modifier.weight(1f).height(54.dp), shape = RoundedCornerShape(14.dp), colors = ButtonDefaults.buttonColors(containerColor = if (key in listOf("÷", "×", "−", "+", "%")) Violet else if (dark) Color(0xFF3D3348) else Color(0xFFF5F0FA))) { Text(key, color = if (key in listOf("÷", "×", "−", "+", "%")) Color.White else if (dark) Color.White else Ink, fontSize = 19.sp) } }
            } }
            Button(onClick = {
                try {
                    val value = SimpleMathParser(expression).parse()
                    result = if (value.isFinite()) String.format(Locale.US, "%.8f", value).trimEnd('0').trimEnd('.') else "Error"
                    history = (listOf("$expression = $result") + history).take(12); error = ""
                } catch (_: Exception) { error = "Check the expression" }
            }, modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(16.dp), colors = ButtonDefaults.buttonColors(containerColor = DeepViolet)) { Text("=  Calculate", color = Color.White, fontSize = 17.sp) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("GST +18%", "GST −18%", "Discount 10%").forEach { action ->
                    OutlinedButton(onClick = {
                        val base = result.toDoubleOrNull() ?: expression.toDoubleOrNull()
                        if (base == null) error = "Calculate or enter an amount first" else {
                            val v = when (action) { "GST +18%" -> base * 1.18; "GST −18%" -> base / 1.18; else -> base * .90 }
                            result = String.format(Locale.US, "%.2f", v); expression = "₹${String.format(Locale.US, "%.2f", base)} · $action"; history = (listOf("$expression = $result") + history).take(12); error = ""
                        }
                    }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 3.dp)) { Text(action, fontSize = 10.sp) }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) { Text("History", fontWeight = FontWeight.Bold, color = if (dark) Color.White else Ink); Spacer(Modifier.weight(1f)); TextButton(onClick = { history = emptyList() }) { Text("Clear") } }
        LazyColumn(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) { items(history) { Text(it, modifier = Modifier.fillMaxWidth().clickable { result = it.substringAfter("= ", result) }.padding(vertical = 5.dp), color = if (dark) Color.LightGray else Muted, fontSize = 12.sp) } }
    }
}

private class SimpleMathParser(private val source: String) {
    private var pos = 0
    fun parse(): Double { val value = expression(); skip(); if (pos != source.length) error("Unexpected input"); return value }
    private fun skip() { while (pos < source.length && source[pos].isWhitespace()) pos++ }
    private fun eat(c: Char): Boolean { skip(); if (pos < source.length && source[pos] == c) { pos++; return true }; return false }
    private fun expression(): Double { var v = term(); while (true) { v = when { eat('+') -> v + term(); eat('-') -> v - term(); else -> return v } } }
    private fun term(): Double { var v = factor(); while (true) { v = when { eat('*') -> v * factor(); eat('/') -> v / factor(); else -> return v } } }
    private fun factor(): Double {
        if (eat('+')) return factor(); if (eat('-')) return -factor()
        val v = if (eat('(')) expression().also { if (!eat(')')) error("Missing )") } else {
            skip(); val start = pos
            while (pos < source.length && (source[pos].isDigit() || source[pos] == '.')) pos++
            if (start == pos) error("Number expected")
            source.substring(start, pos).toDouble()
        }
        return if (eat('%')) v / 100.0 else v
    }
}


@Composable
fun IncomeScreen(
    orders: List<DocumentSnapshot>,
    dark: Boolean
) {
    var historySearch by remember { mutableStateOf("") }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showDeleteConfirmation by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    // Separate persistent income records and reset timestamps.
    var incomeLedger by remember {
        mutableStateOf<List<DocumentSnapshot>>(emptyList())
    }

    var incomeSettings by remember {
        mutableStateOf<DocumentSnapshot?>(null)
    }

    var resetTarget by remember { mutableStateOf<String?>(null) }
    var finalResetTarget by remember { mutableStateOf<String?>(null) }
    var resetting by remember { mutableStateOf(false) }

    // Listen to the permanent income ledger and reset settings.
    DisposableEffect(Unit) {
        val ledgerListener = db.collection(INCOME_LEDGER)
            .addSnapshotListener { snapshot, exception ->
                if (exception != null) {
                    message = "Unable to load income records: ${exception.localizedMessage}"
                } else {
                    incomeLedger = snapshot?.documents ?: emptyList()
                }
            }

        val settingsListener = db.collection(INCOME_SETTINGS)
            .document(INCOME_SETTINGS_DOCUMENT)
            .addSnapshotListener { snapshot, exception ->
                if (exception != null) {
                    message = "Unable to load income settings."
                } else {
                    incomeSettings = snapshot
                }
            }

        onDispose {
            ledgerListener.remove()
            settingsListener.remove()
        }
    }

    // Migrate existing delivered orders to the independent ledger.
    // Existing ledger entries are never overwritten.
    LaunchedEffect(orders) {
        orders.filter {
            it.getString("status")?.lowercase() == "delivered"
        }.forEach { order ->
            backfillDeliveredIncome(order)
        }
    }

    // Remove selections for orders that no longer exist.
    LaunchedEffect(orders) {
        val existingIds = orders.map { it.id }.toSet()
        selectedIds = selectedIds.intersect(existingIds)
    }

    val settings = incomeSettings

    val pendingReset = settings?.getTimestamp("pendingResetAt")
    val monthlyReset = settings?.getTimestamp("monthlyResetAt")
    val yearlyReset = settings?.getTimestamp("yearlyResetAt")
    val lifetimeReset = settings?.getTimestamp("lifetimeResetAt")

    val ledgerOrderIds = incomeLedger.mapNotNull {
        it.getString("orderId")
    }.toSet()

    // Pending orders exclude anything already recorded as earned.
    val pendingOrders = orders.filter { order ->
        val status = order.getString("status")?.lowercase() ?: "new"
        val orderDate = order.getTimestamp("at")

        status != "cancelled" &&
            order.id !in ledgerOrderIds &&
            isAfterCutoff(orderDate, pendingReset)
    }

    val pendingIncome = pendingOrders.sumOf { orderAmount(it) }

    // Income comes from the permanent ledger, never from order documents.
    val ledgerAfterLifetimeReset = incomeLedger.filter {
        isAfterCutoff(
            it.getTimestamp("deliveredAt"),
            lifetimeReset
        )
    }

    val lifetimeIncome = ledgerAfterLifetimeReset.sumOf {
        (it.get("amount") as? Number)?.toDouble() ?: 0.0
    }

    val monthlyEntries = incomeLedger.filter {
        val date = it.getTimestamp("deliveredAt")
        isInCurrentMonth(date) && isAfterCutoff(date, monthlyReset)
    }

    val yearlyEntries = incomeLedger.filter {
        val date = it.getTimestamp("deliveredAt")
        isInCurrentYear(date) && isAfterCutoff(date, yearlyReset)
    }

    val monthlyIncome = monthlyEntries.sumOf {
        (it.get("amount") as? Number)?.toDouble() ?: 0.0
    }

    val yearlyIncome = yearlyEntries.sumOf {
        (it.get("amount") as? Number)?.toDouble() ?: 0.0
    }

    val visibleHistory = orders.filter { order ->
        val q = historySearch.trim().lowercase()

        q.isBlank() ||
            order.id.lowercase().contains(q) ||
            (order.getString("name") ?: "").lowercase().contains(q) ||
            (order.getString("phone") ?: "").contains(q) ||
            (order.getString("status") ?: "").lowercase().contains(q)
    }

    // Delete selected order records only. Ledger records are untouched.
    val selectedDocuments = orders.filter {
        it.id in selectedIds
    }

    val allVisibleSelected = visibleHistory.isNotEmpty() &&
        visibleHistory.all { it.id in selectedIds }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 14.dp,
            end = 14.dp,
            bottom = 28.dp
        ),
        verticalArrangement = Arrangement.spacedBy(11.dp)
    ) {
        // INCOME SUMMARY

        item {
            GlassPanel(
                modifier = Modifier.fillMaxWidth(),
                dark = dark
            ) {
                Text(
                    "Income overview",
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (dark) Color.White else Ink
                )

                Spacer(Modifier.height(4.dp))

                Text(
                    "Your shop's financial summary",
                    fontSize = 11.sp,
                    color = if (dark) Color(0xFFC6B6D4) else Muted
                )

                Spacer(Modifier.height(13.dp))

                IncomeTile(
                    title = "Pending income",
                    amount = formatMoney(pendingIncome),
                    subtitle = "${pendingOrders.size} orders awaiting delivery",
                    dark = dark,
                    accent = Color(0xFFB47C37),
                    onReset = { resetTarget = "pending" }
                )

                Spacer(Modifier.height(9.dp))

                IncomeTile(
                    title = "Monthly earned income",
                    amount = formatMoney(monthlyIncome),
                    subtitle = "${monthlyEntries.size} recorded deliveries this month",
                    dark = dark,
                    accent = Color(0xFF39896C),
                    onReset = { resetTarget = "monthly" }
                )

                Spacer(Modifier.height(9.dp))

                IncomeTile(
                    title = "Yearly earned income",
                    amount = formatMoney(yearlyIncome),
                    subtitle = "${yearlyEntries.size} recorded deliveries this year",
                    dark = dark,
                    accent = Color(0xFF5379B5),
                    onReset = { resetTarget = "yearly" }
                )

                Spacer(Modifier.height(9.dp))

                IncomeTile(
                    title = "Lifetime earned income",
                    amount = formatMoney(lifetimeIncome),
                    subtitle = "${ledgerAfterLifetimeReset.size} recorded income entries",
                    dark = dark,
                    accent = DeepViolet,
                    onReset = { resetTarget = "lifetime" }
                )
            }
        }

        item {
            Text(
                "Income is saved separately from orders. Deleting an order does not " +
                    "remove its recorded earnings. Each reset affects only its own total. " +
                    "Older delivered orders without a delivery date use their order date " +
                    "for monthly/yearly calculations when available.",
                fontSize = 10.sp,
                color = if (dark) Color(0xFFC6B6D4) else Muted,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        }

        // FOREVER HISTORY HEADER

        item {
            GlassPanel(
                modifier = Modifier.fillMaxWidth(),
                dark = dark
            ) {
                Text(
                    "Forever History",
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (dark) Color.White else Ink
                )

                Spacer(Modifier.height(3.dp))

                Text(
                    "Your complete order history",
                    fontSize = 11.sp,
                    color = if (dark) Color(0xFFC6B6D4) else Muted
                )

                Spacer(Modifier.height(11.dp))

                OutlinedTextField(
                    value = historySearch,
                    onValueChange = { historySearch = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = {
                        Text(
                            "Search name, phone, ID or status",
                            fontSize = 12.sp
                        )
                    },
                    shape = RoundedCornerShape(17.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Lavender,
                        unfocusedBorderColor = if (dark) {
                            Color.White.copy(alpha = 0.45f)
                        } else {
                            DeepViolet.copy(alpha = 0.40f)
                        },
                        focusedTextColor = if (dark) Color.White else Ink,
                        unfocusedTextColor = if (dark) Color.White else Ink,
                        focusedContainerColor = Color.White.copy(alpha = 0.08f),
                        unfocusedContainerColor = Color.White.copy(alpha = 0.08f)
                    )
                )

                Spacer(Modifier.height(9.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = allVisibleSelected,
                            onCheckedChange = { checked ->
                                selectedIds = if (checked) {
                                    selectedIds + visibleHistory.map { it.id }
                                } else {
                                    selectedIds - visibleHistory.map { it.id }.toSet()
                                }
                            },
                            colors = CheckboxDefaults.colors(checkedColor = Violet)
                        )

                        Text(
                            "Select all visible",
                            fontSize = 11.sp,
                            color = if (dark) Color.White else Ink
                        )
                    }

                    Text(
                        "${selectedIds.size} selected",
                        fontSize = 11.sp,
                        color = if (dark) Color(0xFFDCC5F5) else DeepViolet,
                        fontWeight = FontWeight.Bold
                    )
                }

                if (selectedIds.isNotEmpty()) {
                    Spacer(Modifier.height(7.dp))

                    LiquidButton(
                        text = if (deleting) {
                            "Deleting..."
                        } else {
                            "Delete selected (${selectedIds.size})"
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (!deleting) showDeleteConfirmation = true
                    }
                }
            }
        }

        // FEEDBACK

        if (message.isNotBlank()) {
            item {
                Text(
                    message,
                    color = if (dark) Color(0xFFDCC5F5) else DeepViolet,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
            }
        }

        // EMPTY HISTORY

        if (visibleHistory.isEmpty()) {
            item {
                GlassPanel(
                    modifier = Modifier.fillMaxWidth(),
                    dark = dark
                ) {
                    Text(
                        if (orders.isEmpty()) {
                            "No order history yet 🌸"
                        } else {
                            "No matching orders found."
                        },
                        color = if (dark) Color.White else Ink,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        // HISTORY RECORDS

        items(
            items = visibleHistory,
            key = { "history_${it.id}" }
        ) { order ->
            ForeverHistoryCard(
                order = order,
                dark = dark,
                selected = order.id in selectedIds,
                onSelectionChange = { checked ->
                    selectedIds = if (checked) {
                        selectedIds + order.id
                    } else {
                        selectedIds - order.id
                    }
                }
            )
        }
    }

    // FIRST RESET CONFIRMATION

    resetTarget?.let { target ->
        val title = when (target) {
            "pending" -> "Reset Pending Income?"
            "monthly" -> "Reset Monthly Income?"
            "yearly" -> "Reset Yearly Income?"
            else -> "Reset Lifetime Income?"
        }

        AlertDialog(
            onDismissRequest = {
                if (!resetting) resetTarget = null
            },
            containerColor = if (dark) Color(0xFF392D45) else Color(0xFFF0E7F8),
            title = {
                Text(
                    title,
                    color = if (dark) Color.White else Ink,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    "This will reset only this income value. Your orders and saved " +
                        "income history will remain unchanged. New eligible income " +
                        "will start accumulating again.",
                    color = if (dark) Color.White else Ink
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        finalResetTarget = target
                        resetTarget = null
                    }
                ) {
                    Text(
                        "Continue",
                        color = if (dark) Color(0xFFDCC5F5) else DeepViolet
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { resetTarget = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    // SECOND, FINAL RESET CONFIRMATION

    finalResetTarget?.let { target ->
        val title = when (target) {
            "pending" -> "Confirm Pending Reset"
            "monthly" -> "Confirm Monthly Reset"
            "yearly" -> "Confirm Yearly Reset"
            else -> "Confirm Lifetime Reset"
        }

        val field = when (target) {
            "pending" -> "pendingResetAt"
            "monthly" -> "monthlyResetAt"
            "yearly" -> "yearlyResetAt"
            else -> "lifetimeResetAt"
        }

        AlertDialog(
            onDismissRequest = {
                if (!resetting) finalResetTarget = null
            },
            containerColor = if (dark) Color(0xFF392D45) else Color(0xFFF0E7F8),
            title = {
                Text(
                    title,
                    color = if (dark) Color.White else Ink,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    "Are you absolutely sure? Only this selected income figure " +
                        "will restart from zero. This action cannot be undone.",
                    color = if (dark) Color.White else Ink
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !resetting,
                    onClick = {
                        resetting = true

                        db.collection(INCOME_SETTINGS)
                            .document(INCOME_SETTINGS_DOCUMENT)
                            .set(
                                mapOf(field to FieldValue.serverTimestamp()),
                                SetOptions.merge()
                            )
                            .addOnSuccessListener {
                                resetting = false
                                finalResetTarget = null
                                message = "Income value reset successfully. New income will accumulate from now."
                            }
                            .addOnFailureListener { exception ->
                                resetting = false
                                message = "Reset failed: ${exception.localizedMessage}"
                                finalResetTarget = null
                            }
                    }
                ) {
                    Text(
                        if (resetting) "Resetting..." else "Yes, reset this value",
                        color = Color(0xFFB3261E)
                    )
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !resetting,
                    onClick = { finalResetTarget = null }
                ) {
                    Text(
                        "Go back",
                        color = if (dark) Color(0xFFDCC5F5) else DeepViolet
                    )
                }
            }
        )
    }

    // BULK DELETE CONFIRMATION

    if (showDeleteConfirmation) {
        AlertDialog(
            onDismissRequest = {
                if (!deleting) showDeleteConfirmation = false
            },
            containerColor = if (dark) Color(0xFF392D45) else Color(0xFFF0E7F8),
            title = {
                Text(
                    "Delete selected history?",
                    color = if (dark) Color.White else Ink,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    "You are about to permanently delete ${selectedDocuments.size} " +
                        "order records from Firebase. This cannot be undone. " +
                        "Saved income ledger entries will not be deleted.",
                    color = if (dark) Color.White else Ink
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !deleting && selectedDocuments.isNotEmpty(),
                    onClick = {
                        deleting = true
                        message = ""

                        deleteOrdersInBatches(
                            documents = selectedDocuments,
                            onSuccess = {
                                deleting = false
                                showDeleteConfirmation = false
                                selectedIds = emptySet()
                                message = "Selected history deleted. Earned income records were preserved."
                            },
                            onFailure = {
                                deleting = false
                                showDeleteConfirmation = false
                                message = "Some records could not be deleted. Please refresh and try again."
                            }
                        )
                    }
                ) {
                    Text(
                        if (deleting) "Deleting..." else "Delete permanently",
                        color = Color(0xFFB3261E)
                    )
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !deleting,
                    onClick = { showDeleteConfirmation = false }
                ) {
                    Text(
                        "Cancel",
                        color = if (dark) Color(0xFFDCC5F5) else DeepViolet
                    )
                }
            }
        )
    }
}

// ---------------------------------------------------------
// INCOME SUMMARY TILE WITH RESET BUTTON
// ---------------------------------------------------------

@Composable
fun IncomeTile(
    title: String,
    amount: String,
    subtitle: String,
    dark: Boolean,
    accent: Color,
    onReset: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(21.dp))
            .background(
                Brush.linearGradient(
                    listOf(
                        Color.White.copy(alpha = if (dark) 0.13f else 0.68f),
                        Color(0xFFDCC9EF).copy(alpha = if (dark) 0.18f else 0.48f),
                        Color.White.copy(alpha = if (dark) 0.10f else 0.62f)
                    )
                )
            )
            .border(
                1.dp,
                Color.White.copy(alpha = 0.75f),
                RoundedCornerShape(21.dp)
            )
            .padding(13.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                title,
                modifier = Modifier.weight(1f),
                fontSize = 12.sp,
                color = if (dark) Color(0xFFD0C0DC) else Muted,
                fontWeight = FontWeight.Medium
            )

            TextButton(
                onClick = onReset,
                contentPadding = PaddingValues(horizontal = 9.dp, vertical = 2.dp)
            ) {
                Text(
                    "Reset",
                    color = Color(0xFFB34E61),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        Text(
            amount,
            fontSize = 21.sp,
            fontWeight = FontWeight.Bold,
            color = if (dark) Color(0xFFDCC5F5) else accent
        )

        Spacer(Modifier.height(3.dp))

        Text(
            subtitle,
            fontSize = 10.sp,
            color = if (dark) Color(0xFFC6B6D4) else Muted
        )
    }
}

// ---------------------------------------------------------
// FOREVER HISTORY ORDER CARD
// ---------------------------------------------------------

@Composable
fun ForeverHistoryCard(
    order: DocumentSnapshot,
    dark: Boolean,
    selected: Boolean,
    onSelectionChange: (Boolean) -> Unit
) {
    val status = order.getString("status") ?: "new"
    val orderedAt = order.getTimestamp("at")
    val deliveredAt = order.getTimestamp("deliveredAt")

    GlassPanel(
        modifier = Modifier.fillMaxWidth(),
        dark = dark
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Checkbox(
                checked = selected,
                onCheckedChange = onSelectionChange,
                colors = CheckboxDefaults.colors(checkedColor = Violet)
            )

            Column(Modifier.weight(1f)) {
                Text(
                    "ORDER #${order.id.take(6).uppercase()}",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (dark) Color(0xFFC9B8D8) else Muted
                )

                Spacer(Modifier.height(4.dp))

                Text(
                    order.getString("name") ?: "Customer",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (dark) Color.White else Ink
                )
            }

            Text(
                formatMoney(orderAmount(order)),
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = if (dark) Color(0xFFDCC5F5) else DeepViolet
            )
        }

        Spacer(Modifier.height(8.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusPill(status.uppercase())
            Spacer(Modifier.width(8.dp))
            Text(
                "COD",
                fontSize = 11.sp,
                color = if (dark) Color(0xFFC9B8D8) else Muted
            )
        }

        Spacer(Modifier.height(13.dp))

        Text(
            "Customer: ${order.getString("name") ?: "Customer"}",
            fontSize = 13.sp,
            color = if (dark) Color.White else Ink
        )

        Spacer(Modifier.height(5.dp))

        Text(
            "Phone: ${order.getString("phone") ?: "Not available"}",
            fontSize = 12.sp,
            color = if (dark) Color(0xFFC9B8D8) else Muted
        )

        HorizontalDivider(
            modifier = Modifier.padding(vertical = 11.dp),
            color = Color(0xFFBCA6D1).copy(alpha = 0.45f)
        )

        Text(
            "Ordered date",
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            color = if (dark) Color(0xFFDCC5F5) else DeepViolet
        )

        Text(
            formatOrderDate(orderedAt),
            fontSize = 12.sp,
            color = if (dark) Color.White else Ink
        )

        Spacer(Modifier.height(9.dp))

        Text(
            "Delivered date",
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            color = if (dark) Color(0xFFDCC5F5) else DeepViolet
        )

        Text(
            if (status.lowercase() == "delivered") {
                formatOrderDate(deliveredAt)
            } else {
                "Not delivered yet"
            },
            fontSize = 12.sp,
            color = if (dark) Color.White else Ink
        )

        if (itemsOf(order).isNotBlank()) {
            Spacer(Modifier.height(10.dp))
            Text(
                itemsOf(order),
                fontSize = 12.sp,
                color = if (dark) Color(0xFFC9B8D8) else Muted
            )
        }
    }
}

// ---------------------------------------------------------
// DASHBOARD TAB
// ---------------------------------------------------------

@Composable
fun DashboardTab(
    text: String,
    selected: Boolean,
    dark: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(15.dp))
            .background(
                if (selected) {
                    Color(0xFFBCA0DE).copy(
                        alpha = if (dark) 0.28f else 0.42f
                    )
                } else {
                    Color.White.copy(alpha = 0.12f)
                }
            )
            .border(
                1.dp,
                if (selected) {
                    Color.White.copy(alpha = 0.8f)
                } else {
                    Color.White.copy(alpha = 0.55f)
                },
                RoundedCornerShape(15.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 9.dp)
    ) {
        Text(
            text,
            color = if (dark) Color.White else Ink,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            fontSize = 11.sp
        )
    }
}

// ---------------------------------------------------------
// DASHBOARD STATISTIC TILE
// ---------------------------------------------------------

@Composable
fun StatTile(
    title: String,
    value: String,
    modifier: Modifier = Modifier,
    dark: Boolean = false
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(21.dp))
            .background(
                Brush.linearGradient(
                    listOf(
                        Color.White.copy(alpha = if (dark) 0.13f else 0.69f),
                        Color(0xFFDCC9EF).copy(alpha = if (dark) 0.18f else 0.50f),
                        Color.White.copy(alpha = if (dark) 0.10f else 0.65f)
                    )
                )
            )
            .border(
                1.dp,
                Color.White.copy(alpha = 0.85f),
                RoundedCornerShape(21.dp)
            )
            .padding(vertical = 12.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            value,
            fontSize = 23.sp,
            fontWeight = FontWeight.Bold,
            color = if (dark) Color(0xFFDCC5F5) else DeepViolet
        )

        Spacer(Modifier.height(3.dp))

        Text(
            title,
            fontSize = 10.sp,
            color = if (dark) Color(0xFFD0C0DC) else Muted
        )
    }
}

// ---------------------------------------------------------
// ORDER CARD
// ---------------------------------------------------------

@Composable
fun OrderCard(
    order: DocumentSnapshot,
    archived: Boolean,
    dark: Boolean,
    onClick: () -> Unit,
    onArchive: () -> Unit,
    onRestore: () -> Unit,
    onDelete: () -> Unit
) {
    val status = (order.getString("status") ?: "new").uppercase()
    val name = order.getString("name") ?: "Customer"
    val phone = order.getString("phone") ?: ""
    val address = order.getString("address") ?: ""
    val total = order.get("total")?.toString() ?: "0"

    GlassPanel(
        modifier = Modifier.fillMaxWidth(),
        dark = dark
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "ORDER #${order.id.take(6).uppercase()}",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (dark) Color(0xFFC9B8D8) else Muted
                )

                Spacer(Modifier.height(3.dp))

                Text(
                    name,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (dark) Color.White else Ink
                )
            }

            Text(
                "₹$total",
                fontSize = 21.sp,
                fontWeight = FontWeight.Bold,
                color = if (dark) Color(0xFFDCC5F5) else DeepViolet
            )
        }

        Spacer(Modifier.height(12.dp))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            StatusPill(status)

            Text(
                "COD",
                fontSize = 11.sp,
                color = if (dark) Color(0xFFC9B8D8) else Muted
            )

            if (archived) {
                Text(
                    "ARCHIVED",
                    fontSize = 11.sp,
                    color = if (dark) Color(0xFFDCC5F5) else DeepViolet,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        Spacer(Modifier.height(13.dp))

        Text(
            "☎  $phone",
            color = if (dark) Color.White else Ink,
            fontSize = 14.sp
        )

        Spacer(Modifier.height(5.dp))

        Text(
            "⌖  $address",
            color = if (dark) Color(0xFFC9B8D8) else Muted,
            fontSize = 13.sp
        )

        Spacer(Modifier.height(7.dp))

        Text(
            "✦  ${itemsOf(order)}",
            color = if (dark) Color.White else Ink,
            fontSize = 13.sp
        )

        Spacer(Modifier.height(16.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(9.dp)
        ) {
            OutlinedButton(
                onClick = onClick,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(15.dp),
                border = BorderStroke(
                    1.dp,
                    Color(0xFF9D82BC).copy(alpha = 0.7f)
                )
            ) {
                Text(
                    "Manage",
                    color = if (dark) Color.White else DeepViolet
                )
            }

            if (archived) {
                LiquidButton(
                    text = "Restore",
                    modifier = Modifier.weight(1f),
                    onClick = onRestore
                )
            } else {
                LiquidButton(
                    text = "Archive",
                    modifier = Modifier.weight(1f),
                    onClick = onArchive
                )
            }
        }

        TextButton(
            onClick = onDelete,
            modifier = Modifier.align(Alignment.End)
        ) {
            Text(
                "Delete permanently",
                color = Color(0xFFB34E61),
                fontSize = 12.sp
            )
        }
    }
}

// ---------------------------------------------------------
// ORDER STATUS PILL
// ---------------------------------------------------------

@Composable
fun StatusPill(status: String) {
    val color = when (status.lowercase()) {
        "new" -> Color(0xFF477EAA)
        "confirmed" -> Color(0xFF8056B5)
        "shipped" -> Color(0xFFAA7A38)
        "delivered" -> Color(0xFF368568)
        "cancelled" -> Color(0xFFB34E61)
        else -> Muted
    }

    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(color.copy(alpha = 0.13f))
            .border(1.dp, color.copy(alpha = 0.40f), CircleShape)
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Text(
            status,
            color = color,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

// ---------------------------------------------------------
// ORDER ACTIONS
// ---------------------------------------------------------
@Composable
fun OrderActionsDialog(
    order: DocumentSnapshot,
    archived: Boolean,
    dark: Boolean,
    onDismiss: () -> Unit,
    onStatus: (String) -> Unit,
    onArchive: () -> Unit,
    onRestore: () -> Unit,
    onDelete: () -> Unit,
    onCall: () -> Unit,
    onWhatsApp: () -> Unit
) {
    val statuses = listOf(
        "confirmed",
        "shipped",
        "delivered",
        "cancelled"
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = if (dark) Color(0xFF392D45) else Color(0xFFF0E7F8),
        title = {
            Text(
                "Order #${order.id.take(6).uppercase()}",
                color = if (dark) Color.White else Ink
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Text(
                    describe(order),
                    color = if (dark) Color.White else Ink
                )

                HorizontalDivider(
                    color = Color(0xFFBCA6D1).copy(alpha = 0.55f)
                )

                Text(
                    "Update order status",
                    fontWeight = FontWeight.Bold,
                    color = if (dark) Color.White else Ink
                )

                statuses.forEach { status ->
                    TextButton(
                        onClick = { onStatus(status) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            "Mark $status",
                            color = if (dark) Color(0xFFDCC5F5) else DeepViolet
                        )
                    }
                }

                HorizontalDivider(
                    color = Color(0xFFBCA6D1).copy(alpha = 0.55f)
                )

                TextButton(
                    onClick = onCall,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Call customer")
                }

                TextButton(
                    onClick = onWhatsApp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("WhatsApp confirmation")
                }

                if (archived) {
                    TextButton(
                        onClick = onRestore,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Restore order")
                    }
                } else {
                    TextButton(
                        onClick = onArchive,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Archive order")
                    }
                }

                TextButton(
                    onClick = onDelete,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        "Delete permanently",
                        color = Color(0xFFB34E61)
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    "Close",
                    color = if (dark) Color(0xFFDCC5F5) else DeepViolet
                )
            }
        }
    )
}

// ---------------------------------------------------------
// BUSINESS SUITE: FINANCE AND ANALYTICS (MERGED)
// ---------------------------------------------------------
private const val FINANCE_ENTRIES = "finance_entries"
private const val SUITE_LEDGER = "income_ledger"
private val SuiteViolet = Color(0xFF9368CC)
private val SuiteDeepViolet = Color(0xFF65439A)
private val SuiteInk = Color(0xFF30243F)
private val SuiteMuted = Color(0xFF786B87)
private const val CHART_HISTORY = "chart_history"

private data class FinanceEntry(
    val id: String,
    val kind: String,
    val title: String,
    val category: String,
    val amount: Double,
    val date: Timestamp,
    val note: String
)

private fun DocumentSnapshot.toFinanceEntry(): FinanceEntry? {
    val amount = (get("amount") as? Number)?.toDouble() ?: return null
    val date = getTimestamp("date") ?: Timestamp.now()
    return FinanceEntry(
        id,
        getString("kind") ?: "expense",
        getString("title") ?: "Untitled",
        getString("category") ?: "Other",
        amount,
        date,
        getString("note") ?: ""
    )
}

@Composable
fun FinanceScreen(
    orders: List<DocumentSnapshot>,
    dark: Boolean,
    onOpenAnalytics: () -> Unit,
    onMenu: () -> Unit
) {
    var entries by remember { mutableStateOf<List<FinanceEntry>>(emptyList()) }
    var ledger by remember { mutableStateOf<List<DocumentSnapshot>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var editor by remember { mutableStateOf<FinanceEntry?>(null) }
    var newKind by remember { mutableStateOf("income") }
    var showEditor by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<FinanceEntry?>(null) }
    var message by remember { mutableStateOf("") }

    DisposableEffect(Unit) {
        val a = db.collection(FINANCE_ENTRIES)
            .orderBy("date", Query.Direction.DESCENDING)
            .addSnapshotListener { s, _ ->
                entries = s?.documents?.mapNotNull {
                    it.toFinanceEntry()
                } ?: emptyList()
                loading = false
            }

        val b = db.collection(SUITE_LEDGER)
            .orderBy("deliveredAt", Query.Direction.DESCENDING)
            .addSnapshotListener { s, _ ->
                ledger = s?.documents ?: emptyList()
            }

        onDispose {
            a.remove()
            b.remove()
        }
    }

    val delivered = ledger.sumOf {
        (it.get("amount") as? Number)?.toDouble() ?: 0.0
    }

    val manualIncome = entries
        .filter { it.kind == "income" }
        .sumOf { it.amount }

    val expenses = entries
        .filter { it.kind == "expense" }
        .sumOf { it.amount }

    val totalIncome = delivered + manualIncome
    val balance = totalIncome - expenses

    val monthEntries = entries.filter {
        sameMonth(it.date.toDate(), Date())
    }

    val monthIncome = ledger.filter {
        sameMonth(
            (it.getTimestamp("deliveredAt")
                ?: it.getTimestamp("at"))?.toDate() ?: Date(0),
            Date()
        )
    }.sumOf {
        (it.get("amount") as? Number)?.toDouble() ?: 0.0
    } + monthEntries
        .filter { it.kind == "income" }
        .sumOf { it.amount }

    val monthExpense = monthEntries
        .filter { it.kind == "expense" }
        .sumOf { it.amount }

    val textColor = if (dark) {
        Color(0xFFF8F2FF)
    } else {
        Color(0xFF30243F)
    }

    val muted = if (dark) {
        Color(0xFFBDB0CE)
    } else {
        Color(0xFF786B87)
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(13.dp)
    ) {
        item {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onMenu) {
                    Text("☰", fontSize = 22.sp, color = SuiteViolet)
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        "Your Money 💜",
                        fontSize = 26.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = textColor
                    )
                    Text(
                        "Take control of your business finances",
                        color = muted,
                        fontSize = 13.sp
                    )
                }

                Text(
                    "₹",
                    fontSize = 26.sp,
                    color = SuiteViolet,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        item {
            GlassPanel(Modifier.fillMaxWidth(), dark) {
                Text("Total Balance", color = muted, fontSize = 14.sp)

                Text(
                    formatMoney(balance),
                    color = if (balance >= 0) {
                        Color(0xFF54DFA0)
                    } else {
                        Color(0xFFE86D9B)
                    },
                    fontSize = 34.sp,
                    fontWeight = FontWeight.ExtraBold
                )

                Text(
                    "Delivered income + manual income − expenses",
                    color = muted,
                    fontSize = 11.sp
                )

                Spacer(Modifier.height(12.dp))

                Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    Button(
                        onClick = {
                            newKind = "income"
                            editor = null
                            showEditor = true
                        },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SuiteDeepViolet
                        )
                    ) {
                        Text("＋ Add Income")
                    }

                    OutlinedButton(
                        onClick = {
                            newKind = "expense"
                            editor = null
                            showEditor = true
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("− Add Expense")
                    }
                }
            }
        }

        item {
            Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                SummaryTile(
                    "Income",
                    formatMoney(monthIncome),
                    "This month",
                    Color(0xFF50D99A),
                    dark,
                    Modifier.weight(1f)
                )

                SummaryTile(
                    "Expenses",
                    formatMoney(monthExpense),
                    "This month",
                    Color(0xFFE76A9A),
                    dark,
                    Modifier.weight(1f)
                )

                SummaryTile(
                    "Savings",
                    formatMoney(monthIncome - monthExpense),
                    "This month",
                    Color(0xFF72AFFF),
                    dark,
                    Modifier.weight(1f)
                )
            }
        }

        item {
            GlassPanel(Modifier.fillMaxWidth(), dark) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Cash Flow",
                            color = textColor,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            "Income and expenses trend",
                            color = muted,
                            fontSize = 11.sp
                        )
                    }

                    TextButton(onClick = onOpenAnalytics) {
                        Text("Insights ↗")
                    }
                }

                val points = (0..6).map { i ->
                    val day = Date(
                        System.currentTimeMillis() - (6 - i) * 86400000L
                    )

                    val inc = entries
                        .filter {
                            it.kind == "income" &&
                                sameDay(it.date.toDate(), day)
                        }
                        .sumOf { it.amount } +
                        ledger.filter {
                            sameDay(
                                (
                                    it.getTimestamp("deliveredAt")
                                        ?: it.getTimestamp("at")
                                )?.toDate() ?: Date(0),
                                day
                            )
                        }.sumOf {
                            (it.get("amount") as? Number)?.toDouble() ?: 0.0
                        }

                    val exp = entries
                        .filter {
                            it.kind == "expense" &&
                                sameDay(it.date.toDate(), day)
                        }
                        .sumOf { it.amount }

                    Pair(inc, exp)
                }

                FinanceLineGraph(
                    points.map { it.first },
                    points.map { it.second },
                    dark,
                    Modifier.fillMaxWidth().height(170.dp)
                )

                Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                    LegendDot("Income", Color(0xFF50D99A))
                    LegendDot("Expenses", Color(0xFFE76A9A))
                }
            }
        }

        item {
            GlassPanel(Modifier.fillMaxWidth(), dark) {
                Text(
                    "Recent Transactions",
                    color = textColor,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold
                )

                Text(
                    "Manual entries are editable at any time. " +
                        "Delivered-order income stays safely linked to its permanent ledger.",
                    color = muted,
                    fontSize = 11.sp
                )
            }
        }

        if (loading) {
            item {
                CircularProgressIndicator()
            }
        }

        if (entries.isEmpty() && !loading) {
            item {
                GlassPanel(Modifier.fillMaxWidth(), dark) {
                    Text("No manual transactions yet", color = textColor)
                    Text(
                        "Use Add Income or Add Expense to start your records.",
                        color = muted
                    )
                }
            }
        }

        items(entries, key = { it.id }) { entry ->
            GlassPanel(Modifier.fillMaxWidth(), dark) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            entry.title,
                            color = textColor,
                            fontWeight = FontWeight.SemiBold
                        )

                        Text(
                            "${entry.category} • ${
                                SimpleDateFormat(
                                    "dd MMM yyyy",
                                    Locale.getDefault()
                                ).format(entry.date.toDate())
                            }",
                            color = muted,
                            fontSize = 11.sp
                        )
                    }

                    Text(
                        (if (entry.kind == "income") "+" else "−") +
                            formatMoney(entry.amount),
                        color = if (entry.kind == "income") {
                            Color(0xFF50D99A)
                        } else {
                            Color(0xFFE76A9A)
                        },
                        fontWeight = FontWeight.Bold
                    )
                }

                Row(
                    horizontalArrangement = Arrangement.End,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    TextButton(
                        onClick = {
                            editor = entry
                            newKind = entry.kind
                            showEditor = true
                        }
                    ) {
                        Text("Edit")
                    }

                    TextButton(onClick = { deleteTarget = entry }) {
                        Text("Delete", color = Color(0xFFE76A9A))
                    }
                }
            }
        }
    }

    if (showEditor) {
        TransactionEditor(
            dark,
            newKind,
            editor,
            onDismiss = { showEditor = false },
            onSave = { title, category, amount, note, date ->
                val data = hashMapOf<String, Any>(
                    "kind" to newKind,
                    "title" to title,
                    "category" to category,
                    "amount" to amount,
                    "note" to note,
                    "date" to Timestamp(date),
                    "updatedAt" to Timestamp.now()
                )

                val ref = editor?.let {
                    db.collection(FINANCE_ENTRIES).document(it.id)
                } ?: db.collection(FINANCE_ENTRIES).document()

                if (editor == null) {
                    data["createdAt"] = Timestamp.now()
                }

                ref.set(data)
                    .addOnSuccessListener {
                        message = "Transaction saved"
                    }
                    .addOnFailureListener {
                        message = it.localizedMessage ?: "Save failed"
                    }

                showEditor = false
            }
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Delete transaction?") },
            text = {
                Text(
                    "${target.title} • ${formatMoney(target.amount)} " +
                        "will be permanently deleted. Your delivered-order income " +
                        "will not be affected."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        db.collection(FINANCE_ENTRIES)
                            .document(target.id)
                            .delete()
                        deleteTarget = null
                    }
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (message.isNotBlank()) {
        AlertDialog(
            onDismissRequest = { message = "" },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = { message = "" }) {
                    Text("OK")
                }
            }
        )
    }
}

@Composable
private fun SummaryTile(
    title: String,
    amount: String,
    subtitle: String,
    tint: Color,
    dark: Boolean,
    modifier: Modifier
) {
    GlassPanel(modifier, dark) {
        Text(
            title,
            color = if (dark) Color(0xFFBDB0CE) else SuiteMuted,
            fontSize = 11.sp
        )
        Text(
            amount,
            color = tint,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            subtitle,
            color = if (dark) Color(0xFFBDB0CE) else SuiteMuted,
            fontSize = 9.sp
        )
    }
}

@Composable
fun AnalyticsScreen(dark: Boolean, onMenu: () -> Unit) {
    var entries by remember { mutableStateOf<List<FinanceEntry>>(emptyList()) }
    var ledger by remember { mutableStateOf<List<DocumentSnapshot>>(emptyList()) }
    var snapshots by remember { mutableStateOf<List<DocumentSnapshot>>(emptyList()) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var confirmDelete by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf("") }
    var openedSnapshot by remember { mutableStateOf<DocumentSnapshot?>(null) }

    DisposableEffect(Unit) {
        val a = db.collection(FINANCE_ENTRIES)
            .orderBy("date", Query.Direction.ASCENDING)
            .addSnapshotListener { s, _ ->
                entries = s?.documents?.mapNotNull {
                    it.toFinanceEntry()
                } ?: emptyList()
            }

        val b = db.collection(SUITE_LEDGER)
            .orderBy("deliveredAt", Query.Direction.ASCENDING)
            .addSnapshotListener { s, _ ->
                ledger = s?.documents ?: emptyList()
            }

        val c = db.collection(CHART_HISTORY)
            .orderBy("savedAt", Query.Direction.DESCENDING)
            .addSnapshotListener { s, _ ->
                snapshots = s?.documents ?: emptyList()
            }

        onDispose {
            a.remove()
            b.remove()
            c.remove()
        }
    }

    val income = ledger.sumOf {
        (it.get("amount") as? Number)?.toDouble() ?: 0.0
    } + entries.filter { it.kind == "income" }.sumOf { it.amount }

    val expense = entries
        .filter { it.kind == "expense" }
        .sumOf { it.amount }

    val net = income - expense
    val darkText = if (dark) Color.White else SuiteInk

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Analytics & Insights",
                    color = darkText,
                    fontSize = 23.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = onMenu) {
                    Text("Menu")
                }
            }
        }

        item {
            GlassPanel(Modifier.fillMaxWidth(), dark) {
                Text(
                    "Business Performance",
                    color = darkText,
                    fontWeight = FontWeight.Bold,
                    fontSize = 18.sp
                )
                Text("Lifetime overview", color = SuiteMuted, fontSize = 11.sp)
                Text(
                    "Income  ${formatMoney(income)}",
                    color = Color(0xFF50D99A),
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "Expenses  ${formatMoney(expense)}",
                    color = Color(0xFFE76A9A),
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "Net profit / loss  ${formatMoney(net)}",
                    color = if (net >= 0) {
                        Color(0xFF50D99A)
                    } else {
                        Color(0xFFE76A9A)
                    },
                    fontSize = 20.sp,
                    fontWeight = FontWeight.ExtraBold
                )
            }
        }

        item {
            GlassPanel(Modifier.fillMaxWidth(), dark) {
                Text(
                    "Income vs Expenses · Trend Graph",
                    color = darkText,
                    fontWeight = FontWeight.Bold
                )

                val inc = (0..11).map { m ->
                    entries.filter {
                        monthIndex(it.date.toDate()) == m &&
                            it.kind == "income"
                    }.sumOf { it.amount } +
                        ledger.filter {
                            monthIndex(
                                (
                                    it.getTimestamp("deliveredAt")
                                        ?: it.getTimestamp("at")
                                )?.toDate() ?: Date(0)
                            ) == m
                        }.sumOf {
                            (it.get("amount") as? Number)?.toDouble() ?: 0.0
                        }
                }

                val exp = (0..11).map { m ->
                    entries.filter {
                        monthIndex(it.date.toDate()) == m &&
                            it.kind == "expense"
                    }.sumOf { it.amount }
                }

                FinanceLineGraph(
                    inc,
                    exp,
                    dark,
                    Modifier.fillMaxWidth().height(190.dp)
                )

                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    LegendDot("Income", Color(0xFF50D99A))
                    LegendDot("Expenses", Color(0xFFE76A9A))
                }
            }
        }

        item {
            Button(
                onClick = {
                    val snap = hashMapOf<String, Any>(
                        "savedAt" to Timestamp.now(),
                        "income" to income,
                        "expense" to expense,
                        "net" to net,
                        "entryCount" to entries.size,
                        "ledgerCount" to ledger.size,
                        "incomeSeries" to (
                            entries.filter { it.kind == "income" }.map { it.amount } +
                                ledger.map {
                                    (it.get("amount") as? Number)?.toDouble() ?: 0.0
                                }
                            ),
                        "expenseSeries" to entries
                            .filter { it.kind == "expense" }
                            .map { it.amount }
                    )

                    db.collection(CHART_HISTORY)
                        .add(snap)
                        .addOnSuccessListener {
                            info = "Chart snapshot saved"
                        }
                        .addOnFailureListener {
                            info = it.localizedMessage ?: "Unable to save chart"
                        }
                },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = SuiteDeepViolet
                )
            ) {
                Text("＋ Save Current Chart to History")
            }
        }

        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Saved Chart History",
                    color = darkText,
                    fontWeight = FontWeight.Bold,
                    fontSize = 18.sp,
                    modifier = Modifier.weight(1f)
                )

                if (selected.isNotEmpty()) {
                    TextButton(onClick = { confirmDelete = true }) {
                        Text("Delete (${selected.size})")
                    }
                }
            }
        }

        items(snapshots, key = { it.id }) { snap ->
            val isSelected = snap.id in selected

            GlassPanel(
                Modifier.fillMaxWidth().clickable {
                    selected = if (isSelected) {
                        selected - snap.id
                    } else {
                        selected + snap.id
                    }
                },
                dark
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = isSelected,
                        onCheckedChange = {
                            selected = if (it) {
                                selected + snap.id
                            } else {
                                selected - snap.id
                            }
                        }
                    )

                    Column(Modifier.weight(1f)) {
                        Text(
                            SimpleDateFormat(
                                "dd MMM yyyy, hh:mm a",
                                Locale.getDefault()
                            ).format(
                                (snap.getTimestamp("savedAt")
                                    ?: Timestamp.now()).toDate()
                            ),
                            color = darkText,
                            fontWeight = FontWeight.SemiBold
                        )

                        Text(
                            "Income ${
                                formatMoney(
                                    (snap.get("income") as? Number)?.toDouble() ?: 0.0
                                )
                            }  •  Expense ${
                                formatMoney(
                                    (snap.get("expense") as? Number)?.toDouble() ?: 0.0
                                )
                            }",
                            color = SuiteMuted,
                            fontSize = 11.sp
                        )

                        Text(
                            "Net ${
                                formatMoney(
                                    (snap.get("net") as? Number)?.toDouble() ?: 0.0
                                )
                            }",
                            color = SuiteViolet,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    TextButton(onClick = { openedSnapshot = snap }) {
                        Text("Open")
                    }
                }
            }
        }

        if (snapshots.isEmpty()) {
            item {
                Text("No saved chart history yet.", color = SuiteMuted)
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete saved charts?") },
            text = {
                Text(
                    "Delete ${selected.size} selected chart snapshot(s)? " +
                        "This does not delete financial transactions."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val batch = db.batch()
                        selected.forEach {
                            batch.delete(db.collection(CHART_HISTORY).document(it))
                        }
                        batch.commit()
                        selected = emptySet()
                        confirmDelete = false
                    }
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    openedSnapshot?.let { snap ->
        val inc = (snap.get("incomeSeries") as? List<*>)
            ?.mapNotNull { (it as? Number)?.toDouble() }
            ?: emptyList()

        val exp = (snap.get("expenseSeries") as? List<*>)
            ?.mapNotNull { (it as? Number)?.toDouble() }
            ?: emptyList()

        AlertDialog(
            onDismissRequest = { openedSnapshot = null },
            title = {
                Text(
                    "Saved chart · ${
                        SimpleDateFormat(
                            "dd MMM yyyy",
                            Locale.getDefault()
                        ).format(
                            (snap.getTimestamp("savedAt")
                                ?: Timestamp.now()).toDate()
                        )
                    }"
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Income ${
                            formatMoney(
                                (snap.get("income") as? Number)?.toDouble() ?: 0.0
                            )
                        }",
                        color = Color(0xFF50D99A)
                    )
                    Text(
                        "Expenses ${
                            formatMoney(
                                (snap.get("expense") as? Number)?.toDouble() ?: 0.0
                            )
                        }",
                        color = Color(0xFFE76A9A)
                    )
                    Text(
                        "Net ${
                            formatMoney(
                                (snap.get("net") as? Number)?.toDouble() ?: 0.0
                            )
                        }"
                    )
                    FinanceLineGraph(
                        inc,
                        exp,
                        dark,
                        Modifier.fillMaxWidth().height(150.dp)
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { openedSnapshot = null }) {
                    Text("Close")
                }
            }
        )
    }

    if (info.isNotBlank()) {
        AlertDialog(
            onDismissRequest = { info = "" },
            text = { Text(info) },
            confirmButton = {
                TextButton(onClick = { info = "" }) {
                    Text("Close")
                }
            }
        )
    }
}

@Composable
private fun FinanceLineGraph(
    first: List<Double>,
    second: List<Double>,
    dark: Boolean,
    modifier: Modifier = Modifier
) {
    Canvas(modifier) {
        val all = first + second
        val max = (all.maxOrNull() ?: 0.0).coerceAtLeast(1.0)

        val left = 12f
        val right = size.width - 12f
        val top = 12f
        val bottom = size.height - 14f

        repeat(4) { i ->
            val y = top + (bottom - top) * i / 3f
            drawLine(
                Color.Gray.copy(alpha = .22f),
                Offset(left, y),
                Offset(right, y),
                1.dp.toPx()
            )
        }

        fun drawSeries(values: List<Double>, color: Color) {
            if (values.isEmpty()) return

            val path = Path()

            values.forEachIndexed { i, v ->
                val x = if (values.size == 1) {
                    (left + right) / 2
                } else {
                    left + (right - left) * i / (values.size - 1)
                }

                val y = bottom - ((v / max).toFloat() * (bottom - top))

                if (i == 0) {
                    path.moveTo(x, y)
                } else {
                    path.lineTo(x, y)
                }
            }

            drawPath(
                path,
                color,
                style = androidx.compose.ui.graphics.drawscope.Stroke(
                    width = 3.dp.toPx(),
                    cap = StrokeCap.Round,
                    join = androidx.compose.ui.graphics.StrokeJoin.Round
                )
            )

            values.forEachIndexed { i, v ->
                val x = if (values.size == 1) {
                    (left + right) / 2
                } else {
                    left + (right - left) * i / (values.size - 1)
                }

                val y = bottom - ((v / max).toFloat() * (bottom - top))
                drawCircle(color, 4.dp.toPx(), Offset(x, y))
            }
        }

        drawSeries(first, Color(0xFF50D99A))
        drawSeries(second, Color(0xFFE76A9A))
    }
}

@Composable
private fun LegendDot(label: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).background(color, CircleShape))
        Spacer(Modifier.width(5.dp))
        Text(label, fontSize = 11.sp, color = SuiteMuted)
    }
}

@Composable
private fun TransactionEditor(
    dark: Boolean,
    kind: String,
    existing: FinanceEntry?,
    onDismiss: () -> Unit,
    onSave: (String, String, Double, String, Date) -> Unit
) {
    var title by remember(existing?.id) {
        mutableStateOf(existing?.title ?: "")
    }

    var category by remember(existing?.id) {
        mutableStateOf(
            existing?.category ?: if (kind == "income") "Sales" else "Other"
        )
    }

    var amount by remember(existing?.id) {
        mutableStateOf(existing?.amount?.toString() ?: "")
    }

    var note by remember(existing?.id) {
        mutableStateOf(existing?.note ?: "")
    }

    var error by remember {
        mutableStateOf("")
    }

    val categories = if (kind == "income") {
        listOf("Sales", "Services", "Other income")
    } else {
        listOf(
            "Materials",
            "Packaging",
            "Shipping",
            "Marketing",
            "Utilities",
            "Other"
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (existing == null) {
                    "Add ${kind.replaceFirstChar { it.uppercase() }}"
                } else {
                    "Edit ${kind.replaceFirstChar { it.uppercase() }}"
                }
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    title,
                    { title = it },
                    label = { Text("Title") },
                    singleLine = true
                )

                OutlinedTextField(
                    amount,
                    { amount = it },
                    label = { Text("Amount (₹)") },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Decimal
                    ),
                    singleLine = true
                )

                Text("Category", fontWeight = FontWeight.SemiBold)

                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    categories.take(3).forEach { c ->
                        FilterChip(
                            selected = category == c,
                            onClick = { category = c },
                            label = { Text(c) }
                        )
                    }
                }

                OutlinedTextField(
                    category,
                    { category = it },
                    label = { Text("Category (editable)") },
                    singleLine = true
                )

                OutlinedTextField(
                    note,
                    { note = it },
                    label = { Text("Note (optional)") }
                )

                if (error.isNotBlank()) {
                    Text(
                        error,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val v = amount.toDoubleOrNull()

                    if (
                        title.isBlank() ||
                        v == null ||
                        v <= 0 ||
                        !v.isFinite()
                    ) {
                        error = "Enter a title and a valid amount greater than zero."
                    } else {
                        onSave(
                            title.trim(),
                            category.trim().ifBlank { "Other" },
                            v,
                            note.trim(),
                            existing?.date?.toDate() ?: Date()
                        )
                    }
                }
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

private fun sameDay(a: Date, b: Date): Boolean {
    val x = java.util.Calendar.getInstance().apply { time = a }
    val y = java.util.Calendar.getInstance().apply { time = b }

    return x.get(java.util.Calendar.YEAR) == y.get(java.util.Calendar.YEAR) &&
        x.get(java.util.Calendar.DAY_OF_YEAR) ==
        y.get(java.util.Calendar.DAY_OF_YEAR)
}

private fun sameMonth(a: Date, b: Date): Boolean {
    val x = java.util.Calendar.getInstance().apply { time = a }
    val y = java.util.Calendar.getInstance().apply { time = b }

    return x.get(java.util.Calendar.YEAR) == y.get(java.util.Calendar.YEAR) &&
        x.get(java.util.Calendar.MONTH) == y.get(java.util.Calendar.MONTH)
}

private fun monthIndex(d: Date): Int =
    java.util.Calendar.getInstance().apply { time = d }
        .get(java.util.Calendar.MONTH)
