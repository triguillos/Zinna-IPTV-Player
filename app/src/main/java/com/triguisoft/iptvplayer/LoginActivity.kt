package com.triguisoft.iptvplayer

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.triguisoft.iptvplayer.databinding.ActivityLoginBinding

class LoginActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val b = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(b.root)
        Xtream.load(this)?.let { b.host.setText(it.host); b.user.setText(it.user); b.pass.setText(it.pass) }
        b.login.setOnClickListener {
            val h = try { Xtream.normalizeHost(b.host.text.toString()) } catch (e: Exception) { null }
            if (h == null || b.user.text.isBlank() || b.pass.text.isBlank()) {
                toast("Rellena servidor, usuario y contraseña")
                return@setOnClickListener
            }
            Xtream.save(this, Account(h, b.user.text.toString().trim(), b.pass.text.toString().trim()))
            Catalog.clear()
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK))
            finish()
        }
    }
}
