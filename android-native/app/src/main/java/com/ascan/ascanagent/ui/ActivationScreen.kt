package com.ascan.ascanagent.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ascan.ascanagent.data.AppConfig
import com.ascan.ascanagent.ui.theme.Accent
import com.ascan.ascanagent.ui.theme.AccentSoft
import com.ascan.ascanagent.ui.theme.Bg
import com.ascan.ascanagent.ui.theme.Card
import com.ascan.ascanagent.ui.theme.Green
import com.ascan.ascanagent.ui.theme.Input
import com.ascan.ascanagent.ui.theme.Line
import com.ascan.ascanagent.ui.theme.Muted
import com.ascan.ascanagent.ui.theme.Red
import com.ascan.ascanagent.ui.theme.Text as ThemeText

/**
 * Tela de ativação: SÓ o código. O endereço do servidor é embutido
 * ([AppConfig.SERVER_BASE]) e nunca aparece nem é editável aqui —
 * mesmo modelo da tela de convite do BotanDrive.
 */
@Composable
fun ActivationScreen(vm: ScanViewModel) {
    val context = LocalContext.current
    var code by remember { mutableStateOf("") }

    Box(
        modifier = Modifier.fillMaxSize().background(Bg).padding(20.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(Card)
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Box(
                modifier = Modifier.size(56.dp).clip(RoundedCornerShape(14.dp)).background(Accent),
                contentAlignment = Alignment.Center
            ) {
                Text("A", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 28.sp)
            }
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                "AScan Agent",
                color = AccentSoft,
                fontWeight = FontWeight.Bold,
                fontSize = 22.sp
            )
            Text(
                "Digite seu código de ativação para entrar.\n" +
                    "O código vale para este aparelho.",
                color = Muted,
                fontSize = 13.sp,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(18.dp))

            OutlinedTextField(
                value = code,
                onValueChange = { code = it },
                label = { Text("Código de ativação") },
                placeholder = { Text("Cole o código aqui", color = Muted) },
                singleLine = true,
                enabled = !vm.activating,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Characters,
                    imeAction = ImeAction.Done
                ),
                keyboardActions = KeyboardActions(
                    onDone = { if (code.isNotBlank()) vm.activate(code) }
                ),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = Input,
                    unfocusedContainerColor = Input,
                    focusedBorderColor = Accent,
                    unfocusedBorderColor = Line,
                    focusedTextColor = ThemeText,
                    unfocusedTextColor = ThemeText,
                    focusedLabelColor = AccentSoft,
                    unfocusedLabelColor = Muted
                ),
                modifier = Modifier.fillMaxWidth()
            )

            if (vm.licenseMessage.isNotBlank()) {
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    vm.licenseMessage,
                    color = Red,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center
                )
            }

            Spacer(modifier = Modifier.height(16.dp))
            Button(
                onClick = { vm.activate(code) },
                enabled = !vm.activating && code.isNotBlank(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Accent,
                    contentColor = Color.White
                ),
                modifier = Modifier.fillMaxWidth().height(48.dp)
            ) {
                if (vm.activating) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        color = Color.White,
                        strokeWidth = 2.dp
                    )
                    Text("  Ativando…", fontSize = 15.sp)
                } else {
                    Text("Ativar", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            TextButton(onClick = {
                runCatching {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(AppConfig.TELEGRAM))
                    )
                }
            }) {
                Text("Não tenho código / pedir ajuda", color = AccentSoft, fontSize = 13.sp)
            }

            Text(
                "Versão ${AppConfig.VERSION}",
                color = Muted,
                fontSize = 11.sp
            )
        }
    }
}

/** Verificando a licença ao abrir (antes de mostrar qualquer tela). */
@Composable
fun LicenseCheckingScreen() {
    Box(
        modifier = Modifier.fillMaxSize().background(Bg),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(color = Accent)
            Spacer(modifier = Modifier.height(12.dp))
            Text("Verificando licença…", color = Muted, fontSize = 13.sp)
        }
    }
}

/**
 * Versão abaixo da mínima: o app não abre até atualizar.
 * O APK vem do servidor licenciado (com o token da licença).
 */
@Composable
fun ForceUpdateScreen(vm: ScanViewModel) {
    val info = vm.updateInfo
    Box(
        modifier = Modifier.fillMaxSize().background(Bg).padding(20.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(Card)
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                "Atualização obrigatória",
                color = AccentSoft,
                fontWeight = FontWeight.Bold,
                fontSize = 20.sp,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                info?.message?.ifBlank { null }
                    ?: "Esta versão não é mais aceita. Atualize para continuar usando.",
                color = Muted,
                fontSize = 13.sp,
                textAlign = TextAlign.Center
            )
            if (info != null && info.version.isNotBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    "${AppConfig.VERSION}  →  ${info.version}",
                    color = ThemeText,
                    fontSize = 13.sp
                )
            }
            if (vm.downloadProgress in 0..100) {
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    if (vm.downloadProgress >= 100) "Pronto — confirme a instalação"
                    else "Baixando… ${vm.downloadProgress}%",
                    color = Green,
                    fontSize = 13.sp
                )
            }
            if (vm.downloadError.isNotBlank()) {
                Spacer(modifier = Modifier.height(10.dp))
                Text(vm.downloadError, color = Red, fontSize = 13.sp, textAlign = TextAlign.Center)
            }
            Spacer(modifier = Modifier.height(16.dp))
            Button(
                onClick = { vm.applyUpdate() },
                enabled = vm.downloadProgress < 0 || vm.downloadProgress == -2,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Accent,
                    contentColor = Color.White
                ),
                modifier = Modifier.fillMaxWidth().height(48.dp)
            ) {
                Text("Atualizar agora", fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}
