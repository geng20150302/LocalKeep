package app.localkeep

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Checkbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    private var destination by mutableStateOf<Uri?>(null)
    private val categories = linkedMapOf(
        "照片与视频" to "通过系统媒体库授权访问",
        "文件与文档" to "由系统文件选择器选择目录",
        "联系人" to "需要单独授权联系人访问",
        "通话记录" to "受系统权限与默认拨号器角色限制",
        "短信" to "受默认短信应用角色与系统限制",
        "App 安装包" to "仅备份可访问的 APK 与应用清单"
    )
    private val selected = mutableStateMapOf<String, Boolean>().apply {
        categories.keys.forEach { put(it, it == "照片与视频" || it == "文件与文档") }
    }
    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            destination = uri
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    HomeScreen(
                        categories = categories,
                        selected = selected,
                        destination = destination,
                        onToggle = { key, value -> selected[key] = value },
                        onChooseFolder = { folderPicker.launch(null) }
                    )
                }
            }
        }
    }
}

@Composable
private fun HomeScreen(
    categories: Map<String, String>,
    selected: Map<String, Boolean>,
    destination: Uri?,
    onToggle: (String, Boolean) -> Unit,
    onChooseFolder: () -> Unit
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("本存", style = MaterialTheme.typography.headlineLarge)
        Text("LocalKeep · 本地备份与恢复", style = MaterialTheme.typography.titleMedium)
        Text("数据只保存到你选择的位置，不上传云端。")
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text("备份内容", style = MaterialTheme.typography.titleLarge)
                categories.forEach { (name, detail) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = selected[name] == true, onCheckedChange = { onToggle(name, it) })
                        Column(Modifier.weight(1f)) {
                            Text(name, style = MaterialTheme.typography.bodyLarge)
                            Text(detail, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text("备份位置", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(8.dp))
                Text(destination?.lastPathSegment ?: "尚未选择备份目录")
                Button(onClick = onChooseFolder) { Text("选择本地目录 / SD 卡 / USB OTG") }
            }
        }
        Text(
            "当前为开发预览：分类选择与目录授权界面已搭建，实际数据导出、增量备份和恢复功能尚未接入。",
            style = MaterialTheme.typography.bodySmall
        )
    }
}
