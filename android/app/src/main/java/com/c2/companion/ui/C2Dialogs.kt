package com.c2.companion.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.c2.companion.memory.C2EncryptedStore
import com.c2.companion.memory.C2MemoryRepository
import com.c2.companion.model.C2MemoryItem
import com.c2.companion.model.C2PendingConfirmation
import com.c2.companion.model.C2SkillItem
import com.c2.companion.model.C2TaskRecord
import com.c2.companion.model.RiskLevel
import com.c2.companion.skills.C2SkillRepository
import com.c2.companion.tasks.C2BackgroundWorker
import com.c2.companion.tasks.C2TaskStore
import com.c2.companion.ui.theme.C2Colors

@Composable
fun C2MemorySkillsDialog(
    store: C2EncryptedStore,
    memoryRepo: C2MemoryRepository,
    skillRepo: C2SkillRepository,
    onDismiss: () -> Unit,
    onStatusToast: (String) -> Unit,
) {
    val context = LocalContext.current
    var tabIdx by remember { mutableIntStateOf(0) }
    var searchQuery by remember { mutableStateOf("") }
    var memList by remember { mutableStateOf(memoryRepo.getMemories()) }
    var skillList by remember { mutableStateOf(skillRepo.getSkills()) }

    var newMemKey by remember { mutableStateOf("") }
    var newMemVal by remember { mutableStateOf("") }
    var newSkillName by remember { mutableStateOf("") }
    var newSkillInst by remember { mutableStateOf("") }
    var backupText by remember { mutableStateOf("") }
    var backupStatus by remember { mutableStateOf<String?>(null) }

    fun refresh() {
        memList = if (searchQuery.isBlank()) memoryRepo.getMemories() else memoryRepo.searchMemories(searchQuery)
        skillList = skillRepo.getSkills()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = C2Colors.GlassSurface,
        title = { Text("Memories, Skills & Data", color = C2Colors.TextPrimary, fontWeight = FontWeight.Bold) },
        text = {
            Column(modifier = Modifier.heightIn(max = 460.dp)) {
                TabRow(
                    selectedTabIndex = tabIdx,
                    containerColor = C2Colors.VoidBg,
                    contentColor = C2Colors.AccentViolet,
                ) {
                    Tab(selected = tabIdx == 0, onClick = { tabIdx = 0 }, text = { Text("Memories (${memList.size})", fontSize = 11.sp) })
                    Tab(selected = tabIdx == 1, onClick = { tabIdx = 1 }, text = { Text("Skills (${skillList.size})", fontSize = 11.sp) })
                    Tab(selected = tabIdx == 2, onClick = { tabIdx = 2 }, text = { Text("Export/Import", fontSize = 11.sp) })
                }

                Spacer(Modifier.height(10.dp))

                when (tabIdx) {
                    0 -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = {
                                searchQuery = it
                                refresh()
                            },
                            label = { Text("Search memories...") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedTextField(
                                value = newMemKey,
                                onValueChange = { newMemKey = it },
                                label = { Text("Key") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = newMemVal,
                                onValueChange = { newMemVal = it },
                                label = { Text("Value") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    if (newMemKey.isNotBlank() && newMemVal.isNotBlank()) {
                                        memoryRepo.upsertMemory("user", newMemKey, newMemVal)
                                        newMemKey = ""
                                        newMemVal = ""
                                        refresh()
                                    }
                                },
                            ) { Text("Save Memory") }
                            OutlinedButton(
                                onClick = {
                                    memoryRepo.clearMemories()
                                    refresh()
                                    onStatusToast("Cleared all saved memories.")
                                },
                            ) { Text("Clear All") }
                        }

                        LazyColumn(
                            modifier = Modifier.heightIn(max = 200.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(memList, key = { it.id }) { m: C2MemoryItem ->
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = C2Colors.VoidBg,
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text("[${m.category}] ${m.key}", color = C2Colors.AccentViolet, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                            Text(m.value, color = C2Colors.TextPrimary, fontSize = 12.sp)
                                        }
                                        IconButton(onClick = {
                                            memoryRepo.deleteMemory(m.id)
                                            refresh()
                                        }) {
                                            Icon(Icons.Default.Delete, "Delete memory", tint = C2Colors.StatusError)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    1 -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = newSkillName,
                            onValueChange = { newSkillName = it },
                            label = { Text("Skill name (e.g. Morning Briefing)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = newSkillInst,
                            onValueChange = { newSkillInst = it },
                            label = { Text("Step-by-step instruction") },
                            maxLines = 3,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Button(
                            onClick = {
                                if (newSkillName.isNotBlank() && newSkillInst.isNotBlank()) {
                                    skillRepo.addOrUpdateSkill(newSkillName, newSkillInst)
                                    newSkillName = ""
                                    newSkillInst = ""
                                    refresh()
                                }
                            },
                        ) { Text("Add / Update Skill") }

                        LazyColumn(
                            modifier = Modifier.heightIn(max = 200.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(skillList, key = { it.id }) { s: C2SkillItem ->
                                Surface(shape = RoundedCornerShape(10.dp), color = C2Colors.VoidBg) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(s.name, color = C2Colors.AccentViolet, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                                            Text(s.instruction, color = C2Colors.TextPrimary, fontSize = 11.sp, maxLines = 2)
                                        }
                                        Switch(
                                            checked = s.enabled,
                                            onCheckedChange = {
                                                skillRepo.toggleSkill(s.id, it)
                                                refresh()
                                            },
                                        )
                                        IconButton(onClick = {
                                            skillRepo.deleteSkill(s.id)
                                            refresh()
                                        }) {
                                            Icon(Icons.Default.Delete, "Delete skill", tint = C2Colors.StatusError)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    2 -> Column(
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    val exported = memoryRepo.exportBackupJson(skillRepo.getSkills(), store.getUserTitle())
                                    backupText = exported
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(ClipData.newPlainText("C2 Backup JSON", exported))
                                    backupStatus = "Exported & copied to clipboard (${exported.length} chars)."
                                },
                            ) { Text("Export & Copy") }
                            OutlinedButton(
                                onClick = {
                                    val res = memoryRepo.importBackupJson(backupText, skillRepo)
                                    res.fold(
                                        onSuccess = { sum ->
                                            store.setUserTitle(sum.userTitle)
                                            refresh()
                                            backupStatus = "Restored ${sum.importedMemories} memories, ${sum.importedSkills} skills."
                                        },
                                        onFailure = {
                                            backupStatus = "Import failed: ${it.message}"
                                        },
                                    )
                                },
                            ) { Text("Import JSON") }
                        }
                        backupStatus?.let {
                            Text(it, color = C2Colors.AccentViolet, fontSize = 12.sp)
                        }
                        OutlinedTextField(
                            value = backupText,
                            onValueChange = { backupText = it },
                            label = { Text("Paste Backup JSON to restore") },
                            minLines = 5,
                            maxLines = 8,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Done") }
        },
    )
}

@Composable
fun C2TasksDialog(
    taskStore: C2TaskStore,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var prompt by remember { mutableStateOf("") }
    var tasks by remember { mutableStateOf(taskStore.getTasks()) }

    fun refresh() {
        tasks = taskStore.getTasks()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = C2Colors.GlassSurface,
        title = { Text("Background Tasks", color = C2Colors.TextPrimary, fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 460.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Background workers run read-only observation safely via WorkManager when online & battery isn't low.",
                    color = C2Colors.TextMuted,
                    fontSize = 11.sp,
                )
                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    label = { Text("Task prompt (e.g. Check battery and unread alerts)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            if (prompt.isNotBlank()) {
                                val created = taskStore.createTask(prompt)
                                C2BackgroundWorker.enqueue(context, created.id, created.prompt)
                                prompt = ""
                                refresh()
                            }
                        },
                    ) { Text("Queue Task") }
                    OutlinedButton(
                        onClick = {
                            taskStore.clearTerminalTasks()
                            refresh()
                        },
                    ) { Text("Clear Finished") }
                }

                LazyColumn(
                    modifier = Modifier.heightIn(max = 260.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(tasks, key = { it.id }) { t: C2TaskRecord ->
                        Surface(shape = RoundedCornerShape(12.dp), color = C2Colors.VoidBg) {
                            Column(modifier = Modifier.fillMaxWidth().padding(10.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = t.status,
                                        color = when (t.status) {
                                            "COMPLETED" -> C2Colors.StatusSuccess
                                            "FAILED", "CANCELLED" -> C2Colors.StatusError
                                            "PAUSED" -> C2Colors.StatusWarning
                                            else -> C2Colors.AccentViolet
                                        },
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 11.sp,
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text("${t.progressPercent}%", color = C2Colors.TextMuted, fontSize = 11.sp)
                                }
                                Text(t.prompt, color = C2Colors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                if (t.status == "RUNNING") {
                                    LinearProgressIndicator(
                                        progress = { t.progressPercent / 100f },
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                    )
                                }
                                t.resultSummary?.takeIf { it.isNotBlank() }?.let { summary ->
                                    Text(summary, color = C2Colors.TextMuted, fontSize = 11.sp, maxLines = 3)
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (t.status == "RUNNING" || t.status == "PENDING") {
                                        TextButton(onClick = {
                                            C2BackgroundWorker.cancelWork(context, t.id)
                                            taskStore.pauseTask(t.id)
                                            refresh()
                                        }) { Text("Pause") }
                                    }
                                    if (t.status == "PAUSED" || t.status == "FAILED" || t.status == "CANCELLED") {
                                        TextButton(onClick = {
                                            taskStore.resumeTask(t.id)
                                            C2BackgroundWorker.enqueue(context, t.id, t.prompt)
                                            refresh()
                                        }) { Text("Retry/Resume") }
                                    }
                                    if (!t.isTerminal) {
                                        TextButton(onClick = {
                                            C2BackgroundWorker.cancelWork(context, t.id)
                                            taskStore.cancelTask(t.id)
                                            refresh()
                                        }) { Text("Cancel") }
                                    }
                                    TextButton(onClick = {
                                        C2BackgroundWorker.cancelWork(context, t.id)
                                        taskStore.deleteTask(t.id)
                                        refresh()
                                    }) { Text("Delete") }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { refresh(); onDismiss() }) { Text("Close") }
        },
    )
}

@Composable
fun C2ConfirmActionDialog(
    pending: C2PendingConfirmation,
    onResolve: (Boolean) -> Unit,
) {
    AlertDialog(
        onDismissRequest = { onResolve(false) },
        containerColor = C2Colors.GlassSurface,
        title = {
            Text(
                text = "Confirm ${pending.riskLevel.name}-Risk Action",
                color = if (pending.riskLevel == RiskLevel.HIGH) C2Colors.StatusWarning else C2Colors.TextPrimary,
                fontWeight = FontWeight.Bold,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(pending.description, color = C2Colors.TextPrimary, fontSize = 14.sp)
                Surface(shape = RoundedCornerShape(8.dp), color = C2Colors.VoidBg) {
                    Text(
                        text = "${pending.toolName}\n${pending.argumentsJson}",
                        color = C2Colors.AccentViolet,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }
        },
        confirmButton = {
            Button(
                colors = ButtonDefaults.buttonColors(containerColor = C2Colors.PrimaryPurple),
                onClick = { onResolve(true) },
            ) { Text("Allow") }
        },
        dismissButton = {
            OutlinedButton(onClick = { onResolve(false) }) { Text("Deny") }
        },
    )
}
