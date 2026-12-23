package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class UsageLogTest {
    private val app get()=RuntimeEnvironment.getApplication()
    private lateinit var db:UsageDatabase
    private var now=at("2026-10-30T12:00:00Z")      // fake clock: tests move it, nothing reads the wall clock
    private fun at(iso:String)=Instant.parse(iso).toEpochMilli()
    private fun log(max:Int=UsageLog.MAX_CALLS)=UsageLog(db,{now},ZoneOffset.UTC,max)
    @Before fun setup() {db=UsageDatabase(app,"u-${UUID.randomUUID()}.db")}

    private fun call(conn:String="c1",feature:String="speech",latency:Long=1000,status:String="ok",cost:Long?=null,source:String="none",
                     maybePaid:Boolean=false,audio:Long?=null) =
        UsageCall("run1",feature,conn,"openai_compatible","CLOUD","whisper-1",status,latency,audioMs=audio,billedMs=audio,costMicros=cost,costSource=source,maybePaid=maybePaid)
    private fun UsageLog.recordPrivate(c:UsageCall)=recordPrivate(PrivateUsage(c.connectionId,c.feature,c.status=="failed",c.audioMs,c.billedMs,
        c.inputTokens,c.outputTokens,c.costMicros,c.credits,c.costSource,c.maybePaid))
    private fun count(table:String)=db.readableDatabase.rawQuery("SELECT COUNT(*) FROM $table",null).use {it.moveToFirst();it.getInt(0)}
    private fun UsageLog.today()=totals(1).single()

    @Test fun `row and daily upsert land together and daily adds up`() {
        val l=log()
        l.record(call(cost=1500,source="reported",audio=30_000));l.record(call(cost=500,source="estimated",audio=10_000))
        l.record(call(status="failed",latency=200))
        assertEquals(3,count("calls"))
        val t=l.today().counters
        assertEquals(3,t.calls);assertEquals(1,t.failures);assertEquals(0,t.privateCalls);assertEquals(40_000,t.audioMs)
        assertEquals(1500,t.reportedMicros);assertEquals(500,t.estimatedMicros)
    }

    @Test fun `a failing daily upsert rolls the call row back`() {
        db.writableDatabase.execSQL("CREATE TRIGGER no_daily BEFORE INSERT ON daily BEGIN SELECT RAISE(ABORT,'boom'); END")
        assertThrows(Exception::class.java) {log().record(call())}
        assertEquals(0,count("calls"));assertEquals(0,count("daily"))
    }

    @Test fun `a private call writes daily only and zero rows`() {
        val l=log()
        l.recordPrivate(call(cost=700,source="reported",audio=5_000))
        assertEquals("private call must not write a calls row",0,count("calls"))      // mutation check: a row here fails this
        assertTrue(l.recent().isEmpty());assertTrue(l.latency().isEmpty())
        val t=l.today().counters
        assertEquals(1,t.calls);assertEquals(1,t.privateCalls);assertEquals(700,t.reportedMicros);assertEquals(5_000,t.audioMs)
    }

    @Test fun `private and normal calls share one daily row`() {
        val l=log();l.record(call());l.recordPrivate(call())
        assertEquals(1,count("daily"));assertEquals(2,l.today().counters.calls);assertEquals(1,l.today().counters.privateCalls);assertEquals(1,count("calls"))
    }

    @Test fun `a maybe paid failure counts only as maybe paid`() {
        val l=log();l.record(call(status="failed",cost=4000,source="estimated",maybePaid=true))
        val t=l.today().counters
        assertEquals(4000,t.maybePaidMicros);assertEquals(0,t.estimatedMicros);assertEquals(0,t.reportedMicros);assertEquals(1,t.failures)
    }

    @Test fun `a reported cost is never replaced by an estimate`() {
        val l=log();l.record(call(cost=900,source="reported"));l.record(call(cost=100,source="estimated"))
        val rows=l.recent().map {it.call.costSource to it.call.costMicros}
        assertEquals(listOf("estimated" to 100L,"reported" to 900L),rows)
        assertEquals(900,l.today().counters.reportedMicros)
    }

    @Test fun `totals split by connection and feature and by window`() {
        val l=log()
        now=at("2026-10-20T10:00:00Z");l.record(call("a"))                       // 10 days ago
        now=at("2026-10-29T10:00:00Z");l.record(call("a"));l.record(call("b","polish"))
        now=at("2026-10-30T10:00:00Z");l.record(call("a"))
        val today=l.totals(1);assertEquals(listOf("a"),today.map {it.connectionId});assertEquals(1,today.single().counters.calls)
        assertEquals(3,l.totals(7).sumOf {it.counters.calls});assertEquals(4,l.totals(30).sumOf {it.counters.calls})
        assertEquals(listOf("a" to "speech","b" to "polish"),l.totals(7).map {it.connectionId to it.feature})
    }

    @Test fun `day boundaries follow the zone`() {
        val l=UsageLog(db,{now},ZoneOffset.ofHours(-8));now=at("2026-10-30T03:00:00Z");l.record(call())      // still Oct 29 in UTC-8
        assertEquals("2026-10-29",l.dailyTotals().single().period)
    }

    @Test fun `a change of time zone applies to a log that is already open`() {
        val before=java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"))
            val l=UsageLog(db,{now});now=at("2026-10-30T03:00:00Z")
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/Los_Angeles"))
            l.record(call())      // still Oct 29 where the phone now is
            val day=db.readableDatabase.rawQuery("SELECT day FROM daily",null).use {it.moveToFirst();it.getString(0)}
            assertEquals("2026-10-29",day)
        } finally {java.util.TimeZone.setDefault(before)}
    }
    @Test fun `recent returns newest first and honours the limit`() {
        val l=log()
        for(i in 1..5) {now+=1000;l.record(call(latency=i.toLong()))}
        assertEquals(listOf(5L,4L,3L),l.recent(3).map {it.call.latencyMs})
    }

    @Test fun `latency median and p95 by connection and feature skip failures`() {
        val l=log()
        for(ms in listOf(100L,200L,300L,400L)) l.record(call(latency=ms))                 // even count: median averages the middle pair
        l.record(call(latency=9_000,status="failed"))
        for(ms in 1..20) l.record(call("b","polish",latency=ms*100L))
        val stats=l.latency().associateBy {it.connectionId}
        assertEquals(4,stats.getValue("c1").calls);assertEquals(250,stats.getValue("c1").medianMs);assertEquals(400,stats.getValue("c1").p95Ms)
        assertEquals(1050,stats.getValue("b").medianMs);assertEquals(1900,stats.getValue("b").p95Ms)       // nearest rank: ceil(0.95*20)=19th
        l.record(call("solo",latency=7));assertEquals(7L,l.latency().first {it.connectionId=="solo"}.p95Ms)
    }

    @Test fun `prune drops old rows and rolls old days into months`() {
        val l=log()
        now=at("2026-06-15T10:00:00Z");l.record(call(cost=100,source="reported"))
        now=at("2026-06-20T10:00:00Z");l.record(call(cost=200,source="reported"))
        now=at("2026-07-10T10:00:00Z");l.record(call(cost=50,source="estimated"))
        now=at("2026-10-30T10:00:00Z");l.record(call(cost=10,source="reported"))
        l.prune()      // cutoff is 2026-08-01: June and July leave `calls` and `daily`, the October day stays
        assertEquals(1,count("calls"));assertEquals(1,count("daily"))
        val months=l.monthlyTotals().associateBy {it.period}
        assertEquals(300,months.getValue("2026-06").counters.reportedMicros);assertEquals(2,months.getValue("2026-06").counters.calls)
        assertEquals(50,months.getValue("2026-07").counters.estimatedMicros)
        l.prune();assertEquals("a second prune adds nothing",300,l.monthlyTotals().first {it.period=="2026-06"}.counters.reportedMicros)
    }

    @Test fun `rolled up days merge into an existing month`() {
        val l=log()
        now=at("2026-06-01T10:00:00Z");l.record(call(cost=1,source="reported"))
        now=at("2026-10-30T10:00:00Z");l.prune()
        now=at("2026-06-02T10:00:00Z");l.record(call(cost=2,source="reported"))      // arrives late, same month
        now=at("2026-10-31T10:00:00Z");l.prune()
        assertEquals(3,l.monthlyTotals().single().counters.reportedMicros)
    }

    @Test fun `months older than thirteen are deleted`() {
        val l=log()
        now=at("2025-08-10T10:00:00Z");l.record(call());now=at("2025-09-10T10:00:00Z");l.record(call())
        now=at("2026-10-30T10:00:00Z");l.prune()
        assertEquals(listOf("2025-09"),l.monthlyTotals().map {it.period})      // 13 months before 2026-10 is 2025-09: that month stays, 2025-08 goes
    }

    @Test fun `the row ceiling deletes the oldest first and keeps daily totals`() {
        val l=log(max=5)
        for(i in 1..8) {now+=1000;l.record(call(latency=i.toLong()))}
        l.prune()
        assertEquals(5,count("calls"));assertEquals(listOf(8L,7L,6L,5L,4L),l.recent().map {it.call.latencyMs});assertEquals(8,l.today().counters.calls)
    }

    @Test fun `prune keeps only the latest old balance snapshot per connection`() {
        val l=log();val d=db.writableDatabase
        fun snap(c:String,t:String)=d.execSQL("INSERT INTO balance(connection_id,fetched_at,unit) VALUES(?,?,'usd')",arrayOf<Any>(c,at(t)))
        snap("a","2026-05-01T00:00:00Z");snap("a","2026-06-01T00:00:00Z");snap("b","2026-10-01T00:00:00Z")
        l.prune();assertEquals(2,count("balance"))
    }

    @Test fun `clearCalls removes rows but keeps daily and monthly totals`() {
        val l=log()
        now=at("2026-06-15T10:00:00Z");l.record(call());now=at("2026-10-30T10:00:00Z");l.prune();l.record(call());l.recordPrivate(call())
        l.clearCalls()
        assertEquals(0,count("calls"));assertEquals(2,l.today().counters.calls);assertEquals(1,l.monthlyTotals().single().counters.calls)
    }

    @Test fun `wipe deletes the file and a fresh one opens empty`() {
        val name="w-${UUID.randomUUID()}.db";val wdb=UsageDatabase(app,name);val l=UsageLog(wdb,{now},ZoneOffset.UTC)
        l.record(call());assertTrue(app.getDatabasePath(name).exists())
        l.wipe();assertFalse(app.getDatabasePath(name).exists())
        assertTrue(l.recent().isEmpty());assertTrue(l.totals(30).isEmpty())
    }

    @Test fun `the schema holds exactly the ADR columns and nothing that can carry text`() {
        val cols=db.readableDatabase.rawQuery("SELECT name FROM pragma_table_info('calls')",null).use {c->generateSequence {if(c.moveToNext())c.getString(0) else null}.toList()}
        assertEquals(listOf("id","at","run_id","feature","connection_id","connection_kind","route","model","status","failure","http_status","latency_ms",
            "audio_ms","billed_ms","input_tokens","output_tokens","cost_micros","credits","cost_source","price_version","maybe_paid","warm","backend","reused"),cols)
        assertEquals(1,db.readableDatabase.rawQuery("PRAGMA secure_delete",null).use {it.moveToFirst();it.getInt(0)})
    }

    @Test fun `free text in a closed or id field is refused`() {
        val l=log()
        assertThrows(IllegalArgumentException::class.java) {l.record(call("My Work Key"))}          // a connection name is not an id
        assertThrows(IllegalArgumentException::class.java) {l.record(call("https://api.example.com"))}
        assertThrows(IllegalArgumentException::class.java) {l.record(call(feature="dictation"))}
        assertThrows(IllegalArgumentException::class.java) {l.record(call().copy(route="HOME"))}
        assertThrows(IllegalArgumentException::class.java) {l.recordPrivate(call("a b"))}
        assertThrows(IllegalArgumentException::class.java) {l.record(call().copy(failure="x".repeat(41)))}
        assertEquals(0,count("calls"));assertEquals(0,count("daily"))
    }

    @Test fun `a long model name is cut to 100 characters`() {
        val l=log();l.record(call().copy(model="m".repeat(300)));assertEquals(100,l.recent().single().call.model.length)
    }

    @Test fun `schema upgrade with no step for the target version fails loudly`() {
        assertEquals(setOf(2,3),UsageDatabase.MIGRATIONS.keys)      // version 2 adds warm and backend, version 3 adds reused; the next version adds its own step
        assertEquals(3,UsageDatabase.VERSION)
        val ex=assertThrows(IllegalStateException::class.java) {db.onUpgrade(db.writableDatabase,3,4)}
        assertTrue(ex.message!!.contains("4"))
    }

    private val v1Calls="""CREATE TABLE calls (id INTEGER PRIMARY KEY, at INTEGER NOT NULL, run_id TEXT NOT NULL, feature TEXT NOT NULL,
            connection_id TEXT NOT NULL, connection_kind TEXT NOT NULL, route TEXT NOT NULL, model TEXT NOT NULL, status TEXT NOT NULL,
            failure TEXT, http_status INTEGER, latency_ms INTEGER NOT NULL, audio_ms INTEGER, billed_ms INTEGER, input_tokens INTEGER,
            output_tokens INTEGER, cost_micros INTEGER, credits INTEGER, cost_source TEXT NOT NULL, price_version TEXT, maybe_paid INTEGER NOT NULL)"""

    @Test fun `upgrading from version 1 keeps the old rows with null columns and new rows carry them`() {
        val name="u1-${UUID.randomUUID()}.db"
        app.openOrCreateDatabase(name,0,null).use {old->
            old.execSQL(v1Calls)
            old.execSQL("INSERT INTO calls(at,run_id,feature,connection_id,connection_kind,route,model,status,latency_ms,cost_source,maybe_paid) VALUES(${now-1000},'r0','speech','c1','openai_compatible','CLOUD','whisper-1','ok',900,'none',0)")
            old.version=1
        }
        val upgraded=UsageDatabase(app,name);val l=UsageLog(upgraded,{now},ZoneOffset.UTC)
        val oldRow=l.recent().single().call
        assertNull(oldRow.warm);assertNull(oldRow.backend);assertNull(oldRow.reused);assertEquals(900,oldRow.latencyMs)
        upgraded.writableDatabase.execSQL("INSERT INTO calls(at,run_id,feature,connection_id,connection_kind,route,model,status,latency_ms,cost_source,maybe_paid,warm,backend) VALUES(${now},'r1','polish','phone','phone','ON_DEVICE','m','ok',500,'none',0,1,'GPU')")
        val newest=l.recent().first().call
        assertEquals(true,newest.warm);assertEquals("GPU",newest.backend);assertNull(newest.reused)
        assertEquals(2,l.recent().size)
        upgraded.close()
    }

    @Test fun `a fresh install has both columns and a stored warm flag and backend read back`() {
        val l=log()
        l.record(call().copy(warm=false,backend="CPU"));l.record(call().copy(warm=null))
        val rows=l.recent()
        assertNull(rows[0].call.warm);assertEquals(false,rows[1].call.warm);assertEquals("CPU",rows[1].call.backend)
        assertThrows(IllegalArgumentException::class.java) {l.record(call().copy(backend="a text that is not a processor"))}
    }

    @Test fun `a stored reused flag reads back as true, false and null`() {
        val l=log();l.record(call().copy(reused=true));l.record(call().copy(reused=false));l.record(call())
        val rows=l.recent().map {it.call.reused}
        assertEquals(setOf<Boolean?>(true,false,null),rows.toSet());assertEquals(3,rows.size)
    }

    @Test fun `a stored backend that is not a processor reads as null and warm reads 1, 0 and anything else`() {
        val l=log();l.record(call());val d=db.writableDatabase
        d.execSQL("UPDATE calls SET backend='x y z', warm=2");val odd=l.recent().single().call
        assertNull(odd.backend);assertNull(odd.warm)
        d.execSQL("UPDATE calls SET backend='GPU', warm=0");assertEquals(false,l.recent().single().call.warm);assertEquals("GPU",l.recent().single().call.backend)
    }

    @Test fun `a downgrade from version 2 recreates the tables`() {
        val l=log();l.record(call().copy(warm=true,backend="CPU"));assertEquals(1,count("calls"))
        db.onDowngrade(db.writableDatabase,2,1);assertEquals(0,count("calls"))
        l.record(call().copy(warm=true,backend="CPU"));assertEquals(1,count("calls"))
    }

    private fun phone(latency:Long,warm:Boolean?,status:String="ok",feature:String="polish",route:String="ON_DEVICE") =
        call(feature=feature,latency=latency,status=status).copy(connectionId="phone",connectionKind="phone",route=route,warm=warm,backend="CPU")

    @Test fun `the phone polishing median is taken over the newest 20 rows, split by warm and cold`() {
        val l=log()
        // Five old cold rows that fall outside the window of 20, then 3 cold and 17 warm ones.
        repeat(5) {now+=1000;l.record(phone(100_000,false))}
        listOf(8_000L,10_000L,12_000L).forEach {now+=1000;l.record(phone(it,false))}
        (1..17).forEach {now+=1000;l.record(phone(it*100L,true))}
        // None of these count: a failed request, speech, a cloud polishing row and a row with no warm flag.
        now+=1000;l.record(phone(999_999,false,status="failed"));l.record(phone(999_999,false,feature="speech"));l.record(phone(999_999,false,route="CLOUD"));l.record(phone(999_999,null))
        // The failed and speech rows above are newer, so the window is those 20 ok phone polishing rows (the three non counted rows are skipped by the filter).
        val m=l.phonePolishLatency()!!
        assertEquals(17,m.warmCount);assertEquals(900L,m.warmMs)          // median of 100..1700
        assertEquals(3,m.coldCount);assertEquals(10_000L,m.coldMs)
        assertNull(log().let {UsageLog(UsageDatabase(app,"empty-${UUID.randomUUID()}.db"),{now},ZoneOffset.UTC).phonePolishLatency()})
    }

    @Test fun `only one side present gives a null for the other`() {
        val l=log();l.record(phone(2_000,true))
        val m=l.phonePolishLatency()!!;assertEquals(2_000L,m.warmMs);assertNull(m.coldMs);assertEquals(0,m.coldCount)
    }

    @Test fun `opening a file from a newer build starts a fresh record`() {
        val l=log();l.record(call());db.onDowngrade(db.writableDatabase,5,1);assertEquals(0,count("calls"));l.record(call());assertEquals(1,count("calls"))
    }
}
