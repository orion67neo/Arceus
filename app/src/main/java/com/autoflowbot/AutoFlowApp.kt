package com.autoflowbot

import android.app.Application
import com.autoflowbot.data.BotRepository

class AutoFlowApp : Application() {
    override fun onCreate() {
        super.onCreate()
        BotRepository.init(this)
    }
}
