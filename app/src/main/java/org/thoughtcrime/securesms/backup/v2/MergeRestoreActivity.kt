package org.thoughtcrime.securesms.backup.v2

import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import org.signal.core.models.AccountEntropyPool
import org.signal.core.models.ServiceId.ACI
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.backup.v2.local.ArchiveFileSystem
import org.thoughtcrime.securesms.backup.v2.local.LocalArchiver
import org.thoughtcrime.securesms.backup.v2.local.SnapshotFileSystem
import org.thoughtcrime.securesms.keyvalue.SignalStore
import java.io.IOException

class MergeRestoreActivity : AppCompatActivity() {

  companion object {
    private val TAG = Log.tag(MergeRestoreActivity::class.java)
  }

  private lateinit var aepInput: EditText
  private lateinit var directoryPath: TextView
  private lateinit var mergeButton: Button
  private lateinit var progressBar: ProgressBar
  private lateinit var statusText: TextView

  private var backupDirUri: Uri? = null

  private val directoryPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
    if (uri != null) {
      backupDirUri = uri
      contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
      directoryPath.text = uri.lastPathSegment ?: uri.toString()
      updateMergeButton()
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    setContentView(android.widget.LinearLayout(this).apply {
      orientation = android.widget.LinearLayout.VERTICAL
      val dp16 = (16 * resources.displayMetrics.density).toInt()
      setPadding(dp16, dp16, dp16, dp16)

      addView(TextView(context).apply {
        text = "Merge Restore from Backup"
        textSize = 20f
        setPadding(0, 0, 0, dp16)
      })

      addView(TextView(context).apply {
        text = "Select the backup directory (signal-backup-*) and enter the 64-character AEP."
        setPadding(0, 0, 0, dp16)
      })

      addView(Button(context).apply {
        text = "Select backup directory"
        setOnClickListener { directoryPicker.launch(null) }
      })

      directoryPath = TextView(context).apply {
        text = "No directory selected"
        setPadding(0, (8 * resources.displayMetrics.density).toInt(), 0, dp16)
      }
      addView(directoryPath)

      addView(TextView(context).apply { text = "Account Entropy Pool (AEP)" })

      aepInput = EditText(context).apply {
        hint = "Paste 64-character AEP"
        isSingleLine = true
        addTextChangedListener(object : android.text.TextWatcher {
          override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
          override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
          override fun afterTextChanged(s: android.text.Editable?) { updateMergeButton() }
        })
      }
      addView(aepInput)

      mergeButton = Button(context).apply {
        text = "Merge Restore"
        isEnabled = false
        setOnClickListener { startMerge() }
      }
      addView(mergeButton)

      progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 100
        visibility = android.view.View.GONE
        layoutParams = android.widget.LinearLayout.LayoutParams(
          android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
          android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp16 }
      }
      addView(progressBar)

      statusText = TextView(context).apply {
        setPadding(0, (8 * resources.displayMetrics.density).toInt(), 0, 0)
      }
      addView(statusText)
    })

    EventBus.getDefault().register(this)
  }

  override fun onDestroy() {
    super.onDestroy()
    EventBus.getDefault().unregister(this)
  }

  private fun updateMergeButton() {
    mergeButton.isEnabled = backupDirUri != null && aepInput.text.toString().trim().length == 64
  }

  @Subscribe(threadMode = ThreadMode.MAIN)
  fun onRestoreEvent(event: RestoreV2Event) {
    when (event.type) {
      RestoreV2Event.Type.PROGRESS_RESTORE -> {
        val total = event.estimatedTotalCount.inWholeBytes
        val read = event.count.inWholeBytes
        if (total > 0) {
          progressBar.progress = ((read * 100) / total).toInt()
        }
        statusText.text = "Restoring... ${read / 1024 / 1024}MB / ${total / 1024 / 1024}MB"
      }
      RestoreV2Event.Type.PROGRESS_FINALIZING -> {
        statusText.text = "Finalizing..."
        progressBar.progress = 95
      }
      else -> {}
    }
  }

  private fun startMerge() {
    val uri = backupDirUri ?: return
    val aepString = aepInput.text.toString().trim()
    if (aepString.length != 64) return

    mergeButton.isEnabled = false
    progressBar.visibility = android.view.View.VISIBLE
    progressBar.progress = 0
    statusText.text = "Starting merge restore..."

    CoroutineScope(Dispatchers.IO).launch {
      try {
        val aep = AccountEntropyPool(aepString)
        val backupKey = aep.deriveMessageBackupKey()

        // We need the source account's ACI — derive backup ID from key and use current ACI as fallback
        // In practice the backup was created from our own Desktop, so ACI matches
        val aci = SignalStore.account.requireAci()

        val self = org.thoughtcrime.securesms.recipients.Recipient.self()
        val selfData = BackupRepository.SelfData(
          aci = self.aci.get(),
          pni = self.pni.get(),
          e164 = self.e164.get(),
          profileKey = org.signal.libsignal.zkgroup.profiles.ProfileKey(self.profileKey)
        )

        // Open the backup directory — try file-based access first (for /sdcard/Download/)
        val backupDir = java.io.File(uri.path ?: throw IOException("Invalid directory URI"))
        val archiveFs = if (backupDir.exists() && backupDir.isDirectory) {
          ArchiveFileSystem.fromFile(this@MergeRestoreActivity, backupDir)
        } else {
          ArchiveFileSystem.fromUri(this@MergeRestoreActivity, uri)
              ?: throw IOException("Cannot open backup directory")
        }

        val snapshotInfo = archiveFs.listSnapshots().firstOrNull()
            ?: throw IOException("No backup snapshots found in directory")

        val snapshotFs = SnapshotFileSystem(this@MergeRestoreActivity, snapshotInfo.file)
        val result = LocalArchiver.importMerge(snapshotFs, selfData, backupKey, aci)

        withContext(Dispatchers.Main) {
          progressBar.progress = 100
          if (result is org.signal.core.util.Result.Success) {
            statusText.text = "Merge restore completed successfully!"
            Toast.makeText(this@MergeRestoreActivity, "Merge restore complete!", Toast.LENGTH_LONG).show()
          } else {
            statusText.text = "Merge restore failed: ${result}"
            Toast.makeText(this@MergeRestoreActivity, "Merge restore failed", Toast.LENGTH_LONG).show()
          }
          mergeButton.isEnabled = true
        }
      } catch (e: Exception) {
        Log.w(TAG, "Merge restore failed", e)
        withContext(Dispatchers.Main) {
          statusText.text = "Error: ${e.message}"
          Toast.makeText(this@MergeRestoreActivity, "Error: ${e.message}", Toast.LENGTH_LONG).show()
          mergeButton.isEnabled = true
        }
      }
    }
  }
}
