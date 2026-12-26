package io.github.wisleymoura.storagecam

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/** Mantém o StorageCam vivo com a tela apagada ou bloqueada. O aviso fixo é uma exigência do Android para isso. */
class Servico : Service() {
    private var texto = ""

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val canal = NotificationChannel("gravacao", "Gravação", NotificationManager.IMPORTANCE_LOW)
        canal.setShowBadge(false)
        getSystemService(NotificationManager::class.java).createNotificationChannel(canal)
        texto = "Iniciando"
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, aviso(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else startForeground(1, aviso())
        Motor.preparar(this)
        Motor.aoMudar = ::atualizar
        atualizar()
    }

    // START_STICKY: se o Android fechar o app por falta de memória, ele mesmo abre de novo.
    override fun onStartCommand(i: Intent?, flags: Int, id: Int) = START_STICKY

    override fun onDestroy() {
        Motor.aoMudar = {}
        super.onDestroy()
    }

    @Synchronized
    private fun atualizar() {
        val novo = Motor.resumo()
        if (novo == texto) return
        texto = novo
        getSystemService(NotificationManager::class.java).notify(1, aviso())
    }

    private fun aviso(): Notification = Notification.Builder(this, "gravacao")
        .setSmallIcon(R.drawable.aviso)
        .setColor(0xff0f5263.toInt())
        .setContentTitle(texto)
        .setOngoing(true)
        .setShowWhen(false)
        .setVisibility(Notification.VISIBILITY_PUBLIC)
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, Atividade::class.java), PendingIntent.FLAG_IMMUTABLE))
        .apply { if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE) }
        .build()

    companion object {
        fun ligar(c: Context) { c.startForegroundService(Intent(c, Servico::class.java)) }
    }
}

/** Liga junto com o celular, e de novo depois de uma atualização do app. */
class Partida : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action in listOf(Intent.ACTION_LOCKED_BOOT_COMPLETED, Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) Servico.ligar(c)
    }
}
