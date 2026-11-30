package works.resolve.key

import android.os.Bundle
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
