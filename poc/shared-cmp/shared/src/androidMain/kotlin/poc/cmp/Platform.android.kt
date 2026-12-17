package poc.cmp

import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview

actual fun platformLabel(): String = "Android (API ${Build.VERSION.SDK_INT})"

// Android-only preview of the shared screen; compile-time proof that
// Android tooling annotations coexist with the common Composable.
@Preview
@Composable
private fun FlyLinkPocAppPreview() {
    FlyLinkPocApp()
}
