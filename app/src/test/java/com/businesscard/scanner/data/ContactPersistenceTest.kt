package com.businesscard.scanner.data

import androidx.room.Room
import androidx.room.withTransaction
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ContactPersistenceTest {
    private lateinit var db: AppDatabase

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
    }

    @After fun tearDown() = db.close()

    @Test fun mergePreservesBothHistories() = runBlocking {
        val cards = db.businessCardDao()
        val logs = db.interactionLogDao()
        val first = BusinessCard(personName = "First")
        val second = BusinessCard(personName = "Second")
        val firstId = cards.insert(first)
        val secondId = cards.insert(second)
        logs.insert(InteractionLog(cardId = firstId, timestamp = 1, type = "Note", note = "first"))
        logs.insert(InteractionLog(cardId = secondId, timestamp = 2, type = "Call", note = "second"))

        cards.mergeCards(first.copy(id = firstId, personName = "Merged"), second.copy(id = secondId))

        assertNull(cards.getCardById(secondId))
        assertEquals("Merged", cards.getCardById(firstId)?.personName)
        assertEquals(setOf("first", "second"), logs.getAllLogs().map { it.note }.toSet())
        assertEquals(setOf(firstId), logs.getAllLogs().map { it.cardId }.toSet())
    }

    @Test fun transactionRollsBackContactAndHistoryOnFailure() = runBlocking {
        val cards = db.businessCardDao()
        val logs = db.interactionLogDao()
        try {
            db.withTransaction {
                val id = cards.insert(BusinessCard(personName = "Restored"))
                logs.insert(InteractionLog(cardId = id, type = "Note", note = "history"))
                error("invalid backup")
            }
        } catch (_: IllegalStateException) { }
        assertEquals(0, cards.getCount())
        assertEquals(0, logs.getAllLogs().size)
    }
}
