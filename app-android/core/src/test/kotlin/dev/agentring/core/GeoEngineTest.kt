package dev.agentring.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeoEngineTest {
    // ~111 m per 0.001° of latitude.
    private val home = Zone("home.exit", "Home", 19.1000, 72.8500, radiusM = 200.0, exitRadiusM = 50.0,
        triggers = listOf("exit"), wifiBssids = listOf("aa:bb:cc:dd:ee:ff"))
    private val gym = Zone("gym.enter", "Gym", 19.1200, 72.8500, radiusM = 200.0, triggers = listOf("enter"))
    private val office = Zone("office.exit", "Office", 19.1500, 72.8500, radiusM = 200.0, exitRadiusM = 50.0,
        triggers = listOf("exit"))

    /** A fix [northM] metres north of [z]'s centre. */
    private fun at(z: Zone, northM: Double, acc: Double = 10.0, t: Long = 1_000L, speed: Double? = null) =
        GeoFix(z.lat + northM / 111_195.0, z.lng, acc, t, speed)

    @Test
    fun `distance is about right`() {
        val d = GeoEngine.distanceM(19.1, 72.85, 19.101, 72.85)
        assertEquals(111.2, d, 0.5)
    }

    @Test
    fun `arriving fires once, only after being outside`() {
        val e = GeoEngine().apply { setZones(listOf(gym)) }
        assertTrue(e.onFix(at(gym, 1_000.0)).isEmpty())
        assertTrue(e.onFix(at(gym, 400.0)).isEmpty())
        val c = e.onFix(at(gym, 150.0, t = 5_000))
        assertEquals(listOf(GeoCrossing("gym.enter", "enter", 5_000, "gps")), c)
        // Wandering around the edge doesn't ring again: re-arming needs radius + 300 m.
        assertTrue(e.onFix(at(gym, 260.0)).isEmpty())
        assertTrue(e.onFix(at(gym, 150.0)).isEmpty())
        e.onFix(at(gym, 600.0))
        assertEquals(1, e.onFix(at(gym, 100.0)).size)
    }

    @Test
    fun `already there when watching starts is not an arrival`() {
        val e = GeoEngine().apply { setZones(listOf(gym)) }
        assertTrue(e.onFix(at(gym, 50.0)).isEmpty())
        assertEquals(GeoEngine.Side.INSIDE, e.side("gym.enter", "enter"))
    }

    @Test
    fun `inaccurate fixes are ignored`() {
        val e = GeoEngine().apply { setZones(listOf(gym)) }
        e.onFix(at(gym, 1_000.0))
        assertTrue(e.onFix(at(gym, 0.0, acc = 500.0)).isEmpty())
        assertEquals(GeoEngine.Side.OUTSIDE, e.side("gym.enter", "enter"))
    }

    @Test
    fun `leaving home is detected when its Wi-Fi drops and a fix agrees`() {
        val e = GeoEngine().apply { setZones(listOf(home)) }
        e.onWifi("AA:BB:CC:DD:EE:FF", 0)
        assertEquals(GeoEngine.Side.INSIDE, e.side("home.exit", "exit"))
        assertTrue(e.onWifi(null, 10_000).isEmpty())
        assertTrue(e.needsFixNow())
        val c = e.onFix(at(home, 35.0, acc = 15.0, t = 14_000))
        assertEquals(listOf(GeoCrossing("home.exit", "exit", 14_000, "wifi")), c)
        assertFalse(e.needsFixNow())
    }

    @Test
    fun `a Wi-Fi blip at home doesn't count`() {
        val e = GeoEngine().apply { setZones(listOf(home)) }
        e.onWifi("aa:bb:cc:dd:ee:ff", 0)
        e.onWifi(null, 10_000)
        assertTrue(e.onFix(at(home, 5.0, acc = 12.0)).isEmpty())
        assertEquals(GeoEngine.Side.INSIDE, e.side("home.exit", "exit"))
        // Wi-Fi back before any fix also cancels.
        e.onWifi("aa:bb:cc:dd:ee:ff", 20_000)
        e.onWifi(null, 30_000)
        assertTrue(e.onWifi("aa:bb:cc:dd:ee:ff", 32_000).isEmpty())
        assertTrue(e.onTick(60_000).isEmpty())
    }

    @Test
    fun `no fix after the Wi-Fi dropped still fires, after the confirm window`() {
        val e = GeoEngine().apply { setZones(listOf(home)) }
        e.onWifi("aa:bb:cc:dd:ee:ff", 0)
        e.onWifi(null, 10_000)
        assertTrue(e.onTick(25_000).isEmpty())
        assertEquals(listOf(GeoCrossing("home.exit", "exit", 30_000, "wifi")), e.onTick(30_000))
    }

    @Test
    fun `leaving without Wi-Fi needs a fix clearly past the exit radius`() {
        val e = GeoEngine().apply { setZones(listOf(office)) }
        e.onFix(at(office, 10.0, acc = 20.0))
        assertEquals(GeoEngine.Side.INSIDE, e.side("office.exit", "exit"))
        // 60 m with 20 m accuracy: maybe still at the door.
        assertTrue(e.onFix(at(office, 60.0, acc = 20.0)).isEmpty())
        assertEquals(1, e.onFix(at(office, 75.0, acc = 15.0, t = 9_000)).size)
        // Coming back and leaving again fires again (re-armed by being inside).
        e.onFix(at(office, 5.0))
        assertEquals(1, e.onFix(at(office, 90.0)).size)
    }

    @Test
    fun `polling is slow far away and fast near a boundary`() {
        val e = GeoEngine().apply { setZones(listOf(gym)) }
        assertEquals(GeoEngine.MIN_INTERVAL_MS, e.nextIntervalMs()) // no fix yet
        e.onFix(at(gym, 20_000.0))
        assertEquals(GeoEngine.MAX_INTERVAL_MS, e.nextIntervalMs())
        assertFalse(e.wantsHighAccuracy())
        e.onFix(at(gym, 600.0))
        assertEquals(50_000.0, e.nextIntervalMs().toDouble(), 5.0) // 400 m to the edge at 8 m/s
        assertTrue(e.wantsHighAccuracy())
        e.onFix(at(gym, 600.0, speed = 20.0)) // driving: 400 m at 30 m/s
        assertEquals(13_333.0, e.nextIntervalMs().toDouble(), 5.0)
        e.onFix(at(gym, 210.0))
        assertEquals(GeoEngine.MIN_INTERVAL_MS, e.nextIntervalMs())
    }

    @Test
    fun `at home on its Wi-Fi the leave zone needs no polling`() {
        val e = GeoEngine().apply { setZones(listOf(home)) }
        e.onWifi("aa:bb:cc:dd:ee:ff", 0)
        e.onFix(at(home, 5.0))
        assertEquals(GeoEngine.MAX_INTERVAL_MS, e.nextIntervalMs())
        assertFalse(e.wantsHighAccuracy())
    }

    @Test
    fun `changing the zones keeps what is known about unchanged ones`() {
        val e = GeoEngine().apply { setZones(listOf(gym)) }
        e.onFix(at(gym, 1_000.0))
        e.setZones(listOf(gym, office))
        assertEquals(GeoEngine.Side.OUTSIDE, e.side("gym.enter", "enter"))
        // The new zone is judged silently from the last fix.
        assertEquals(GeoEngine.Side.OUTSIDE, e.side("office.exit", "exit"))
        assertEquals(2, e.zoneCount)
        assertEquals(1, e.onFix(at(gym, 100.0)).size)
    }

    @Test
    fun `geo events parse`() {
        val z = Event.parse("""{"type":"geo.zones","id":"evt_1","ts":1,"seq":2,"version":3}""")
        assertTrue(z is Event.GeoZones)
        val l = Event.parse("""{"type":"geo.locate","id":"evt_2","ts":1,"request_id":"loc_X","expires_at":9}""")
        assertEquals("loc_X", (l as Event.GeoLocate).requestId)
        val list = ProtocolJson.decodeFromString(ZoneList.serializer(),
            """{"zones":[{"zone_id":"a","name":"A","lat":1.5,"lng":2,"radius_m":200,"triggers":["enter","exit"]}],"version":1}""")
        assertTrue(list.zones[0].onEnter && list.zones[0].onExit)
    }
}
