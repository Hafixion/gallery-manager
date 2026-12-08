package app.gallerymanager

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.platform.LocalLifecycleOwner
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val myBuild = packageManager.getPackageInfo(packageName, 0).longVersionCode.toInt()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF7CC4FF), background = Color(0xFF0F1115), surface = Color(0xFF171B23))) {
                var update by remember { mutableStateOf<Update?>(null) }
                val owner = LocalLifecycleOwner.current
                DisposableEffect(owner) {
                    val obs = LifecycleEventObserver { _, e ->
                        if (e == Lifecycle.Event.ON_RESUME) thread { update = Updater.latest()?.takeIf { it.build > myBuild } }
                    }
                    owner.lifecycle.addObserver(obs); onDispose { owner.lifecycle.removeObserver(obs) }
                }
                Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding().padding(24.dp)) {
                    update?.let { u ->
                        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("Update ready (build ${u.build})", Modifier.weight(1f), color = Color.White)
                                Button(onClick = { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u.apkUrl))) }) { Text("Update") }
                            }
                        }
                        Spacer(Modifier.height(16.dp))
                    }
                    Text("Gallery Manager", style = MaterialTheme.typography.headlineMedium, color = Color.White)
                    Text("build $myBuild", color = Color(0xFF8B94A5))
                }
            }
        }
    }
}
