package com.tanghuang.silentledger

import android.app.Application
import com.tanghuang.silentledger.core.database.LedgerRepository
import com.tanghuang.silentledger.core.database.RoomLedgerRepository

class SilentLedgerApplication : Application() {

    val repository: LedgerRepository by lazy {
        RoomLedgerRepository.create(applicationContext)
    }
}
