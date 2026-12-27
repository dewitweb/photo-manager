package io.github.dewitweb.nasbackup.app.gallery

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.dewitweb.nasbackup.app.R

/** "Timeline | Per folder" switch at the top of the gallery tabs. */
@Composable
fun ViewModeToggle(byFolder: Boolean, onChange: (byFolder: Boolean) -> Unit, modifier: Modifier = Modifier) {
    SingleChoiceSegmentedButtonRow(modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
        SegmentedButton(
            selected = !byFolder,
            onClick = { onChange(false) },
            shape = SegmentedButtonDefaults.itemShape(0, 2),
            modifier = Modifier.testTag("viewTimeline"),
        ) { Text(stringResource(R.string.gallery_view_timeline)) }
        SegmentedButton(
            selected = byFolder,
            onClick = { onChange(true) },
            shape = SegmentedButtonDefaults.itemShape(1, 2),
            modifier = Modifier.testTag("viewFolders"),
        ) { Text(stringResource(R.string.gallery_view_folders)) }
    }
}
