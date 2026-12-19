
package com.mvhandmades.orders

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
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.*
import androidx.work.*
import com.google.android.gms.tasks.Tasks
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import java.util.concurrent.TimeUnit

// ---------------------------------------------------------
// FIREBASE AND ORDER HELPERS
// ---------------------------------------------------------

val db get() = FirebaseFirestore.getInstance()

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

    val msg = "Hello ${d.getString("name")}! 🌸 Thank you for shopping with MV Handmades.\n" +
        "Your order #${d.id.take(6).uppercase()} was placed successfully.\n" +
        "${itemsOf(d)}\nTotal: ₹${d.get("total")} (Cash on Delivery). " +
        "We will confirm your delivery shortly. Have a lovely day!"

    return Intent(
        Intent.ACTION_VIEW,
        Uri.parse("https://wa.me/$num?text=${Uri.encode(msg)}")
    )
}

// ---------------------------------------------------------
// ORDER NOTIFICATIONS
// ---------------------------------------------------------

fun alert(c: Context, d: DocumentSnapshot) {
    val seen = c.getSharedPreferences("seen", 0)
    if (seen.getBoolean(d.id, false)) return
    seen.edit().putBoolean(d.id, true).apply()

    val nm = c.getSystemService(NotificationManager::class.java)

    nm.createNotificationChannel(
        NotificationChannel(
            "orders",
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

    val notification = Notification.Builder(c, "orders")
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

        val manager = getSystemService(NotificationManager::class.java)

        manager.createNotificationChannel(
            NotificationChannel(
                "live",
                "Order listening",
                NotificationManager.IMPORTANCE_MIN
            )
        )

        val notification = Notification.Builder(this, "live")
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setContentTitle("MV Store is listening for new orders")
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
        if (FirebaseAuth.getInstance().currentUser != null) {
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(
                    Intent(context, OrderService::class.java)
                )
            } else {
                context.startService(
                    Intent(context, OrderService::class.java)
                )
            }
        }
    }
}

// ---------------------------------------------------------
// LAVENDER LIQUID ACRYLIC COLOUR PALETTE
// ---------------------------------------------------------

private val Lavender = Color(0xFFB88AFF)
private val Violet = Color(0xFF8050D6)
private val DeepViolet = Color(0xFF57318E)
private val Ink = Color(0xFF302442)
private val Muted = Color(0xFF81738F)
private val PaleLavender = Color(0xFFF1E8FF)
private val GlassWhite = Color(0xBFFFFFFF)

// ---------------------------------------------------------
// MAIN ACTIVITY
// ---------------------------------------------------------

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)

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

    DisposableEffect(Unit) {
        val listener = FirebaseAuth.AuthStateListener {
            user = it.currentUser
        }

        FirebaseAuth.getInstance().addAuthStateListener(listener)

        onDispose {
            FirebaseAuth.getInstance().removeAuthStateListener(listener)
        }
    }

    MaterialTheme(
        colorScheme = lightColorScheme(
            primary = Violet,
            secondary = Lavender,
            background = PaleLavender,
            surface = Color.White
        )
    ) {
        LiquidBackground {
            if (user == null) {
                LoginScreen()
            } else {
                OrdersScreen(activity)
            }
        }
    }
}

// ---------------------------------------------------------
// LIQUID BACKGROUND
// ---------------------------------------------------------

@Composable
fun LiquidBackground(content: @Composable BoxScope.() -> Unit) {

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.linearGradient(
                    colors = listOf(
                        Color(0xFFD8C2FF),
                        Color(0xFFF6F0FF),
                        Color(0xFFE7D8FF),
                        Color(0xFFCBB0F5)
                    )
                )
            )
    ) {

        Box(
            modifier = Modifier
                .offset(x = (-70).dp, y = 80.dp)
                .size(220.dp)
                .blur(65.dp)
                .background(
                    Color(0xFFB38AFF).copy(alpha = 0.55f),
                    CircleShape
                )
        )

        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .offset(x = 70.dp, y = 50.dp)
                .size(260.dp)
                .blur(75.dp)
                .background(
                    Color(0xFF9B72E8).copy(alpha = 0.35f),
                    CircleShape
                )
        )

        content()
    }
}

// ---------------------------------------------------------
// GLASS PANEL
// ---------------------------------------------------------

@Composable
fun GlassPanel(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(27.dp))
            .background(
                Brush.linearGradient(
                    colors = listOf(
                        Color(0xDFFFFFFF),
                        Color(0xA8F3E9FF),
                        Color(0xBFFFFFFF),
                        Color(0x80DCCAFF)
                    )
                )
            )
            .border(
                width = 1.3.dp,
                brush = Brush.linearGradient(
                    colors = listOf(
                        Color.White,
                        Color(0xBFFFFFFF),
                        Color(0x80A77BE8),
                        Color.White
                    )
                ),
                shape = RoundedCornerShape(27.dp)
            )
            .padding(16.dp),
        content = content
    )
}

// ---------------------------------------------------------
// GLASS BUTTON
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
                        Color(0xFFD7B8FF),
                        Color(0xFF9B6AE5),
                        Color(0xFF7040BC)
                    )
                )
            )
            .border(
                1.dp,
                Color.White.copy(alpha = 0.85f),
                RoundedCornerShape(20.dp)
            )
            .clickable(onClick = onClick)
            .padding(vertical = 13.dp, horizontal = 18.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            color = Color.White,
            fontWeight = FontWeight.Bold
        )
    }
}

// ---------------------------------------------------------
// LOGIN SCREEN
// ---------------------------------------------------------

@Composable
fun LoginScreen() {

    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(22.dp),
        contentAlignment = Alignment.Center
    ) {

        GlassPanel(
            modifier = Modifier.fillMaxWidth()
        ) {

            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {

                Box(
                    modifier = Modifier
                        .size(116.dp)
                        .clip(CircleShape)
                        .background(
                            Brush.linearGradient(
                                listOf(
                                    Color.White,
                                    Color(0xFFE6D5FF),
                                    Color(0xFFB88AFF)
                                )
                            )
                        )
                        .border(2.dp, Color.White, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "MV",
                        fontSize = 39.sp,
                        fontWeight = FontWeight.Bold,
                        color = DeepViolet
                    )
                }

                Spacer(Modifier.height(18.dp))

                Text(
                    "MV Handmades",
                    fontSize = 27.sp,
                    fontWeight = FontWeight.Bold,
                    color = Ink
                )

                Text(
                    "Handcrafted with love.",
                    color = Muted,
                    fontSize = 13.sp
                )
            }

            Spacer(Modifier.height(28.dp))

            Text(
                "Welcome back",
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                color = Ink
            )

            Text(
                "Sign in to manage your shop orders.",
                color = Muted,
                fontSize = 13.sp
            )

            Spacer(Modifier.height(18.dp))

            OutlinedTextField(
                value = email,
                onValueChange = { email = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("Owner email") },
                shape = RoundedCornerShape(18.dp)
            )

            Spacer(Modifier.height(12.dp))

            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("Password") },
                visualTransformation = PasswordVisualTransformation(),
                shape = RoundedCornerShape(18.dp)
            )

            if (error.isNotBlank()) {
                Spacer(Modifier.height(10.dp))
                Text(error, color = Color(0xFFB3261E))
            }

            Spacer(Modifier.height(18.dp))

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

@Composable
fun OrdersScreen(activity: MainActivity) {

    val context = activity

    var orders by remember {
        mutableStateOf<List<DocumentSnapshot>>(emptyList())
    }

    var selectedTab by remember { mutableStateOf("Active") }
    var search by remember { mutableStateOf("") }
    var selectedOrder by remember { mutableStateOf<DocumentSnapshot?>(null) }
    var deleteOrder by remember { mutableStateOf<DocumentSnapshot?>(null) }
    var showTips by remember { mutableStateOf(false) }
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

        onDispose {
            registration.remove()
        }
    }

    LaunchedEffect(Unit) {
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

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "poll",
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<PollWorker>(
                    15,
                    TimeUnit.MINUTES
                )
                    .setConstraints(
                        Constraints.Builder()
                            .setRequiredNetworkType(NetworkType.CONNECTED)
                            .build()
                    )
                    .build()
            )
        } catch (_: Exception) {
            // The live order screen can still work if background service startup is restricted.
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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
    ) {

        // HEADER

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {

            Box(
                modifier = Modifier
                    .size(49.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.linearGradient(
                            listOf(Color.White, Color(0xFFD5B8FF), Lavender)
                        )
                    )
                    .border(1.dp, Color.White, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "MV",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    color = DeepViolet
                )
            }

            Spacer(Modifier.width(12.dp))

            Column(Modifier.weight(1f)) {
                Text(
                    "MV Handmades",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = Ink
                )
                Text(
                    "Owner dashboard",
                    fontSize = 12.sp,
                    color = Muted
                )
            }

            TextButton(
                onClick = {
                    FirebaseAuth.getInstance().signOut()
                    context.stopService(
                        Intent(context, OrderService::class.java)
                    )
                }
            ) {
                Text("Sign out", color = DeepViolet)
            }
        }

        // DASHBOARD STATISTICS

        GlassPanel(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
        ) {

            Text(
                "Your shop overview",
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = Ink
            )

            Spacer(Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                StatTile("Active", activeCount.toString(), Modifier.weight(1f))
                StatTile("Archived", archivedCount.toString(), Modifier.weight(1f))
                StatTile("Total", orders.size.toString(), Modifier.weight(1f))
            }
        }

        Spacer(Modifier.height(14.dp))

        // SEARCH

        OutlinedTextField(
            value = search,
            onValueChange = { search = it },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            singleLine = true,
            placeholder = {
                Text("Search customer, phone or order ID")
            },
            shape = RoundedCornerShape(20.dp)
        )

        // ACTIVE AND ARCHIVED TABS

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {

            FilterChip(
                selected = selectedTab == "Active",
                onClick = { selectedTab = "Active" },
                label = { Text("Active ($activeCount)") }
            )

            Spacer(Modifier.width(8.dp))

            FilterChip(
                selected = selectedTab == "Archived",
                onClick = { selectedTab = "Archived" },
                label = { Text("Archived ($archivedCount)") }
            )

            Spacer(Modifier.weight(1f))

            TextButton(onClick = { showTips = true }) {
                Text("Alerts help", color = DeepViolet, fontSize = 12.sp)
            }
        }

        if (error.isNotBlank()) {
            Text(
                error,
                color = Color(0xFFB3261E),
                modifier = Modifier.padding(16.dp)
            )
        }

        // ORDER LIST

        when {

            loading -> {
                Box(
                    Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(color = Violet)
                }
            }

            visibleOrders.isEmpty() -> {
                Box(
                    Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    GlassPanel(Modifier.fillMaxWidth()) {
                        Text(
                            if (selectedTab == "Active")
                                "No active orders yet 🌸"
                            else
                                "No archived orders.",
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            color = Ink
                        )

                        Text(
                            "Your orders will appear here.",
                            color = Muted
                        )
                    }
                }
            }

            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        bottom = 28.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(13.dp)
                ) {

                    items(
                        items = visibleOrders,
                        key = { it.id }
                    ) { order ->

                        OrderCard(
                            order = order,
                            archived = selectedTab == "Archived",
                            onClick = { selectedOrder = order },
                            onArchive = {
                                order.reference.update("archived", true)
                            },
                            onRestore = {
                                order.reference.update("archived", false)
                            },
                            onDelete = {
                                deleteOrder = order
                            }
                        )
                    }
                }
            }
        }
    }

    // ORDER MANAGEMENT DIALOG

    selectedOrder?.let { order ->

        OrderActionsDialog(
            order = order,
            archived = order.getBoolean("archived") == true,
            onDismiss = { selectedOrder = null },

            onStatus = { status ->
                order.reference.update("status", status)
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

            title = {
                Text("Permanently delete order?")
            },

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
                    "Allow Auto-launch and background activity. " +
                    "Lock MV Store in Recent apps."

            "samsung" in manufacturer ->
                "Samsung: Settings > Battery > Background usage limits. " +
                    "Add MV Store to Never sleeping apps."

            else ->
                "Allow notifications and unrestricted battery use for MV Store."
        }

        AlertDialog(
            onDismissRequest = { showTips = false },

            title = {
                Text("Keep order alerts reliable")
            },

            text = {
                Text(how)
            },

            confirmButton = {
                TextButton(
                    onClick = {
                        showTips = false

                        context.startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                                .setData(
                                    Uri.parse("package:${context.packageName}")
                                )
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
// DASHBOARD STATISTIC TILE
// ---------------------------------------------------------

@Composable
fun StatTile(
    title: String,
    value: String,
    modifier: Modifier = Modifier
) {

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(19.dp))
            .background(
                Brush.linearGradient(
                    listOf(
                        Color(0xCFFFFFFF),
                        Color(0x80DCCAFF),
                        Color(0xBFFFFFFF)
                    )
                )
            )
            .border(
                1.dp,
                Color.White.copy(alpha = 0.9f),
                RoundedCornerShape(19.dp)
            )
            .padding(vertical = 12.dp, horizontal = 5.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {

        Text(
            value,
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
            color = DeepViolet
        )

        Text(
            title,
            fontSize = 11.sp,
            color = Muted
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
        modifier = Modifier.fillMaxWidth()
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
                    color = Muted
                )

                Text(
                    name,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    color = Ink
                )
            }

            Text(
                "₹$total",
                fontSize = 21.sp,
                fontWeight = FontWeight.Bold,
                color = DeepViolet
            )
        }

        Spacer(Modifier.height(10.dp))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {

            StatusPill(status)

            Text("COD", fontSize = 11.sp, color = Muted)

            if (archived) {
                Text(
                    "ARCHIVED",
                    fontSize = 11.sp,
                    color = DeepViolet,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        Text(
            "☎  $phone",
            color = Ink,
            fontSize = 14.sp
        )

        Spacer(Modifier.height(4.dp))

        Text(
            "⌖  $address",
            color = Muted,
            fontSize = 13.sp
        )

        Spacer(Modifier.height(6.dp))

        Text(
            "✦  ${itemsOf(order)}",
            color = Ink,
            fontSize = 13.sp
        )

        Spacer(Modifier.height(14.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {

            OutlinedButton(
                onClick = onClick,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(15.dp)
            ) {
                Text("Manage")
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
                color = Color(0xFFB3261E),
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
        "new" -> Color(0xFF2879B9)
        "confirmed" -> Color(0xFF7951B5)
        "shipped" -> Color(0xFFB27A24)
        "delivered" -> Color(0xFF23865B)
        "cancelled" -> Color(0xFFB34B59)
        else -> Muted
    }

    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(color.copy(alpha = 0.12f))
            .border(
                1.dp,
                color.copy(alpha = 0.35f),
                CircleShape
            )
            .padding(horizontal = 12.dp, vertical = 5.dp)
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

        title = {
            Text("Order #${order.id.take(6).uppercase()}")
        },

        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(7.dp)
            ) {

                Text(describe(order), color = Ink)

                HorizontalDivider()

                Text(
                    "Update order status",
                    fontWeight = FontWeight.Bold,
                    color = Ink
                )

                statuses.forEach { status ->

                    TextButton(
                        onClick = { onStatus(status) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Mark $status")
                    }
                }

                HorizontalDivider()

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
                        color = Color(0xFFB3261E)
                    )
                }
            }
        },

        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close")
            }
        }
    )
}
