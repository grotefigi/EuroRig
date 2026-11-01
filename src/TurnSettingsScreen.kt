package com.a0soft.gphone.camonitor.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.a0soft.gphone.camonitor.data.webrtc.TurnConfig
import com.a0soft.gphone.camonitor.data.webrtc.TurnConfigRepository

@Composable
fun TurnSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val repository = remember(context) { TurnConfigRepository(context.applicationContext) }
    val initialResult = remember(repository) { runCatching { repository.load() } }
    val initial = initialResult.getOrDefault(TurnConfig())
    var urls by remember { mutableStateOf(initial.urls) }
    var username by remember { mutableStateOf(initial.username) }
    var password by remember { mutableStateOf(initial.password) }
    var forceRelay by remember { mutableStateOf(initial.forceRelay) }
    var error by remember { mutableStateOf(initialResult.exceptionOrNull()?.message ?: "") }
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("Back") }
            Text("Remote access / TURN", style = MaterialTheme.typography.titleLarge)
        }
        Text("Configure the SAME TURN service on both devices. Use revocable or temporary credentials.")
        OutlinedTextField(value=urls, onValueChange={ urls=it }, modifier=Modifier.fillMaxWidth(),
            label={ Text("TURN URL(s), separated by comma") },
            placeholder={ Text("turn:example.org:3478?transport=udp") }, minLines=2)
        OutlinedTextField(value=username, onValueChange={ username=it },
            modifier=Modifier.fillMaxWidth(), label={ Text("TURN username") }, singleLine=true)
        OutlinedTextField(value=password, onValueChange={ password=it },
            modifier=Modifier.fillMaxWidth(), label={ Text("TURN password") }, singleLine=true,
            visualTransformation=PasswordVisualTransformation())
        Row(verticalAlignment=Alignment.CenterVertically) {
            Checkbox(checked=forceRelay, onCheckedChange={ forceRelay=it })
            Text("Force TURN relay (test)")
        }
        Text("Changing settings affects only NEW connections.",
            style=MaterialTheme.typography.bodySmall)
        if(error.isNotEmpty()) Text(error, color=MaterialTheme.colorScheme.error)
        Spacer(Modifier.height(4.dp))
        Button(onClick={
            val saved=runCatching { repository.save(TurnConfig(urls,username,password,forceRelay)) }
            if(saved.isSuccess) onBack() else error=saved.exceptionOrNull()?.message ?: "Save failed"
        }) { Text("Save") }
    }
}
