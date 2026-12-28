package com.tanghuang.silentledger

import android.app.Application
import com.tanghuang.silentledger.core.database.LedgerRepository
import com.tanghuang.silentledger.core.database.RoomLedgerRepository
import com.tanghuang.silentledger.service.DraftIngestionQueue

class SilentLedgerApplication : Application() {

    val repository: LedgerRepository by lazy {
        RoomLedgerRepository.create(applicationContext)
    }

    val draftQueue: DraftIngestionQueue by lazy {
        DraftIngestionQueue(applicationContext, repository)
    }

    override fun onCreate() {
        super.onCreate()
        // Trigger startup drain of any spooled drafts left from a prior process kill
        draftQueue.triggerDrain()
    }
}
