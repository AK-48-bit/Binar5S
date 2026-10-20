package com.example.binar5s

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.example.binar5s.ui.BinarApp
import com.example.binar5s.ui.theme.Binar5STheme

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val session = (application as BinarApplication).container.session

        setContent {
            Binar5STheme {
                BinarApp(session)
            }
        }
    }
}
