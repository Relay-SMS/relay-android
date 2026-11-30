package com.relay.sms.data.local.db

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.dao.ScheduledMessageDao
import com.relay.sms.data.local.db.entity.ScheduledMessageEntity
import com.relay.sms.domain.model.ScheduledState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Round 71 — `ScheduledMessageDao.observeVisibleCount`, the count
 * behind the bottom menu's "Scheduled" item: exactly the rows the
 * Scheduled screen shows (pending + failed), so the tab appears
 * while anything is actionable and disappears when the last row is
 * sent, cancelled or deleted.
 */
@RunWith(AndroidJUnit4::class)
class ScheduledMessageDaoCountTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: ScheduledMessageDao

    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.scheduledMessageDao()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun countIsZeroWithNoRows(): Unit = runBlocking {
        assertThat(dao.observeVisibleCount().first()).isEqualTo(0)
    }

    @Test
    fun countCoversPendingAndFailedButNotSentOrCancelled(): Unit = runBlocking {
        dao.upsert(row(ScheduledState.PENDING))
        dao.upsert(row(ScheduledState.SENDING))
        dao.upsert(row(ScheduledState.FAILED))
        dao.upsert(row(ScheduledState.INTERRUPTED))
        dao.upsert(row(ScheduledState.SENT))
        dao.upsert(row(ScheduledState.CANCELLED))

        assertThat(dao.observeVisibleCount().first()).isEqualTo(4)
    }

    @Test
    fun countDropsToZeroWhenTheLastRowIsSent(): Unit = runBlocking {
        val id = dao.upsert(row(ScheduledState.PENDING))
        assertThat(dao.observeVisibleCount().first()).isEqualTo(1)

        dao.setState(id, ScheduledState.SENT)

        assertThat(dao.observeVisibleCount().first()).isEqualTo(0)
    }

    @Test
    fun countDropsToZeroWhenTheLastRowIsCancelled(): Unit = runBlocking {
        val id = dao.upsert(row(ScheduledState.PENDING))
        assertThat(dao.observeVisibleCount().first()).isEqualTo(1)

        dao.setState(id, ScheduledState.CANCELLED)

        assertThat(dao.observeVisibleCount().first()).isEqualTo(0)
    }

    @Test
    fun countDropsToZeroWhenTheLastRowIsDeleted(): Unit = runBlocking {
        val id = dao.upsert(row(ScheduledState.PENDING))
        assertThat(dao.observeVisibleCount().first()).isEqualTo(1)

        dao.delete(id)

        assertThat(dao.observeVisibleCount().first()).isEqualTo(0)
    }

    private fun row(state: ScheduledState) = ScheduledMessageEntity(
        conversationId = null,
        addressesCsv = "+33600000001",
        body = "scheduled",
        scheduledAt = System.currentTimeMillis() + 3_600_000L,
        state = state,
        createdAt = System.currentTimeMillis(),
    )
}
