package com.gtstore.agent

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.gtstore.PureBlack
import com.gtstore.RedAccent
import com.gtstore.TextMuted
import com.gtstore.TextWhite

@Composable
fun AgentScreen(modifier: Modifier = Modifier) {
    var testInput by remember { mutableStateOf("") }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(PureBlack)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "TESTE AGENTE (MÍNIMO)",
            color = TextWhite
        )

        Text(
            text = "Se você vê este texto em fundo preto, a navegação para AgentScreen funciona.",
            color = TextMuted
        )

        OutlinedTextField(
            value = testInput,
            onValueChange = { testInput = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("Campo de teste") },
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = TextWhite,
                unfocusedTextColor = TextWhite,
                focusedBorderColor = RedAccent,
                unfocusedBorderColor = TextMuted,
                focusedLabelColor = RedAccent,
                unfocusedLabelColor = TextMuted,
                cursorColor = RedAccent
            )
        )
    }
}
