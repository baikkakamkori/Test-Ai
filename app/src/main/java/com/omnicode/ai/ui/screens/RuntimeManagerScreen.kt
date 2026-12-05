package com.omnicode.ai.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.omnicode.ai.runtime.LinuxRuntimeManager
import kotlinx.coroutines.launch

@Composable
fun RuntimeManagerScreen(runtime: LinuxRuntimeManager) {
    val logs by runtime.terminalLogs.collectAsState()
    val omniRunning by runtime.isOmniRouteRunning.collectAsState()
    val openRunning by runtime.isOpenCodeRunning.collectAsState()
    var command by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val scrollState = rememberScrollState()

    LaunchedEffect(logs) {
        scrollState.scrollTo(scrollState.maxValue)
    }

    Column(modifier = Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Android 16 PRoot Ubuntu Terminal", style = MaterialTheme.typography.titleLarge)

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                if (omniRunning) runtime.stopOmniRoute() else scope.launch { runtime.startOmniRoute() }
            }) { Text(if (omniRunning) "Stop OmniRoute" else "Start OmniRoute") }

            Button(onClick = {
                if (openRunning) runtime.stopOpenCodeServer() else scope.launch { runtime.startOpenCodeServer() }
            }) { Text(if (openRunning) "Stop OpenCode" else "Start OpenCode") }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Color.Black)
                .padding(8.dp)
                .verticalScroll(scrollState)
        ) {
            Text(logs, color = Color(0xFF3FB950), fontFamily = FontFamily.Monospace, fontSize = 12.sp)
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = command,
                onValueChange = { command = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text("Ubuntu bash command (e.g. opencode --version)") }
            )
            Button(onClick = {
                if (command.isNotBlank()) {
                    val cmd = command
                    command = ""
                    scope.launch { runtime.executeInUbuntu(cmd) }
                }
            }) { Text("Exec") }
        }
    }
}
