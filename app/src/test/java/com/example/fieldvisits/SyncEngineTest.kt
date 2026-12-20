package com.example.fieldvisits

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncEngineTest {

    private class InMemoryVisitStore : VisitStore {
        private val visits = mutableListOf<Visit>()

        override fun getTodayVisits(): List<Visit> = visits.toList()

        override fun getUnsyncedVisits(): List<Visit> =
            visits.filter { it.syncStatus != SyncStatus.SYNCED }

        override fun insertVisit(visit: Visit) {
            visits.removeAll { it.id == visit.id }
            visits.add(visit)
        }

        override fun updateSyncStatus(id: String, status: SyncStatus, retryCount: Int) {
            val idx = visits.indexOfFirst { it.id == id }
            if (idx >= 0) {
                visits[idx] = visits[idx].copy(syncStatus = status, retryCount = retryCount)
            }
        }
    }

    @Test
    fun offlineVisitFailsWithRetriesThenSyncsWhenSignalReturns() = runBlocking {
        var online = false
        val store = InMemoryVisitStore()
        val api = FakeSyncApi(networkChecker = { online }, latencyMillis = 0L)
        val engine = SyncEngine(
            store = store,
            syncClient = api,
            maxAttempts = 2,
            retryDelayMillis = 0L
        )

        val visit = engine.saveVisitLocally(
            shopName = "Gupta General Store",
            outcome = VisitOutcome.INTERESTED,
            note = "Wants monthly restock",
            photoPath = null
        )
        engine.syncPendingVisits()

        val afterOffline = store.getTodayVisits().first { it.id == visit.id }
        assertEquals(SyncStatus.FAILED, afterOffline.syncStatus)
        assertEquals(2, afterOffline.retryCount)

        online = true
        engine.syncPendingVisits()

        val afterOnline = store.getTodayVisits().first { it.id == visit.id }
        assertEquals(SyncStatus.SYNCED, afterOnline.syncStatus)
        assertEquals(0, store.getUnsyncedVisits().size)
    }
}