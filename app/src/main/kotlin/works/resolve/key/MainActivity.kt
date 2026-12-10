package works.resolve.key

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import works.resolve.key.ui.KeyApp
import works.resolve.key.ui.KeyViewModel
import works.resolve.key.ui.theme.KeyTheme

class MainActivity : ComponentActivity() {

    private val viewModel: KeyViewModel by viewModels {
        (application as KeyApplication).viewModelFactory
    }

    // This is the public Activity callback; lint sees the restricted AndroidX base class.
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val forward = when (event.keyCode) {
            KeyEvent.KEYCODE_PAGE_DOWN -> true
            KeyEvent.KEYCODE_PAGE_UP -> false
            else -> return super.dispatchKeyEvent(event)
        }
        if (!event.hasNoModifiers() || !viewModel.uiState.value.canCycleAttention) {
            return super.dispatchKeyEvent(event)
        }
        // Handle before the focused composer or list can scroll. One step per physical press.
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            viewModel.cycleAttention(forward)
        }
        return true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            KeyTheme {
                KeyApp(viewModel)
            }
        }
    }
}
