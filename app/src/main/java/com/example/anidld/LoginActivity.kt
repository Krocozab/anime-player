package com.example.anidld

import android.content.SharedPreferences
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.drinkless.tdlib.TdApi

class LoginActivity : AppCompatActivity() {
    private lateinit var apiIdEdit: EditText
    private lateinit var apiHashEdit: EditText
    private lateinit var phoneEdit: EditText
    private lateinit var codeEdit: EditText
    private lateinit var passwordEdit: EditText
    private lateinit var statusText: TextView
    private lateinit var prefs: SharedPreferences
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_login)

        prefs = getSharedPreferences("anidld", MODE_PRIVATE)
        apiIdEdit = findViewById(R.id.apiIdEdit)
        apiHashEdit = findViewById(R.id.apiHashEdit)
        phoneEdit = findViewById(R.id.phoneEdit)
        codeEdit = findViewById(R.id.codeEdit)
        passwordEdit = findViewById(R.id.passwordEdit)
        statusText = findViewById(R.id.loginStatus)

        apiIdEdit.setText(prefs.getInt(KEY_API_ID, 0).takeIf { it != 0 }?.toString().orEmpty())
        apiHashEdit.setText(prefs.getString(KEY_API_HASH, ""))

        findViewById<Button>(R.id.continueBtn).setOnClickListener { doStep() }
    }

    private fun doStep() {
        if (busy) return
        val apiId = apiIdEdit.text.toString().trim().toIntOrNull() ?: 0
        val apiHash = apiHashEdit.text.toString().trim()
        val phone = phoneEdit.text.toString().trim()
        val code = codeEdit.text.toString().trim()
        val password = passwordEdit.text.toString().trim()

        if (apiId == 0 || apiHash.isBlank()) {
            Toast.makeText(this, "Введите api_id и api_hash", Toast.LENGTH_SHORT).show()
            return
        }

        busy = true
        statusText.text = "Подключаюсь к Telegram..."
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val client = TgTdlib.clientFor(this@LoginActivity, apiId, apiHash)
                    repeat(6) {
                        when (val state = TgTdlib.authState(client)) {
                            is TdApi.AuthorizationStateWaitPhoneNumber -> {
                                if (phone.isBlank()) {
                                    throw Exception("Введите номер телефона")
                                }
                                TgTdlib.send(client, TdApi.SetAuthenticationPhoneNumber(phone, null))
                            }

                            is TdApi.AuthorizationStateWaitCode -> {
                                if (code.isBlank()) {
                                    throw Exception("Введите код из SMS")
                                }
                                TgTdlib.send(client, TdApi.CheckAuthenticationCode(code))
                            }

                            is TdApi.AuthorizationStateWaitPassword -> {
                                if (password.isBlank()) {
                                    throw Exception("Введите пароль 2FA")
                                }
                                TgTdlib.send(client, TdApi.CheckAuthenticationPassword(password))
                            }

                            is TdApi.AuthorizationStateReady -> return@withContext "OK"

                            else -> throw Exception("Неподдерживаемое состояние входа: ${state.javaClass.simpleName}")
                        }
                    }
                    "Повторите кнопку ещё раз"
                } catch (e: Exception) {
                    "Ошибка: ${e.message}"
                }
            }

            statusText.text = result
            busy = false
            if (result == "OK") {
                prefs.edit()
                    .putInt(KEY_API_ID, apiId)
                    .putString(KEY_API_HASH, apiHash)
                    .putBoolean(KEY_LOGGED_IN, true)
                    .apply()
                Toast.makeText(this@LoginActivity, "Вы вошли в Telegram", Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }

    companion object {
        const val KEY_API_ID = "api_id"
        const val KEY_API_HASH = "api_hash"
        const val KEY_LOGGED_IN = "logged_in"
    }
}
