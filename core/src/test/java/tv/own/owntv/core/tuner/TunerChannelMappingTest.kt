package tv.own.owntv.core.tuner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TunerChannelMappingTest {

    private val hw0 = "com.mediatek.tvinput/.dtv.TunerInputService/HW0"

    private fun row(
        id: Long,
        name: String?,
        number: String?,
        onid: Int? = 2,
        tsid: Int? = 2041,
        sid: Int? = id.toInt(),
        type: String? = "SERVICE_TYPE_AUDIO_VIDEO",
        browsable: Boolean = true,
        scrambled: Boolean? = false,
        input: String? = hw0,
        description: String? = null,
    ) = TunerChannelRow(id, input, name, number, onid, tsid, sid, type, browsable, scrambled, description)

    @Test
    fun `the DVB triplet keys a channel, so a rescan's new _id keeps it`() {
        val before = TunerChannelMapping.map(hw0, listOf(row(10, "BBC One Lon HD", "101", sid = 6301))).first.single()
        val after = TunerChannelMapping.map(hw0, listOf(row(731, "BBC One Lon HD", "101", sid = 6301))).first.single()
        assertEquals("dvb:2.2041.6301", before.remoteId)
        assertEquals(before.remoteId, after.remoteId)
        assertEquals("content://android.media.tv/channel/731", after.streamUrl)
    }

    @Test
    fun `missing DVB ids fall back to number and name`() {
        val ch = TunerChannelMapping.map(hw0, listOf(row(5, "BBC News HD", "231", onid = null))).first.single()
        assertEquals("num:231|BBC News HD", ch.remoteId)
    }

    @Test
    fun `other inputs, hidden, scrambled and nameless rows are left out`() {
        val (channels, report) = TunerChannelMapping.map(
            hw0,
            listOf(
                row(1, "BBC One", "101"),
                row(2, "Philips stream", "1", input = "org.droidtv.fastip/.Input"),
                row(3, "Hidden", "900", browsable = false),
                row(4, "Sky Sports", "401", scrambled = true),
                row(5, " ", "500"),
            ),
        )
        assertEquals(listOf("BBC One"), channels.map { it.name })
        assertEquals(1, report.otherInput)
        assertEquals(1, report.notBrowsable)
        assertEquals(1, report.scrambled)
        assertEquals(1, report.nameless)
    }

    @Test
    fun `categories follow the service type, and numeric names go to Other`() {
        val channels = TunerChannelMapping.map(
            hw0,
            listOf(
                row(1, "BBC One", "101"),
                row(2, "BBC Radio 2", "702", type = "SERVICE_TYPE_AUDIO"),
                row(3, "50265", null),
                row(4, "Data", "999", type = "SERVICE_TYPE_OTHER"),
            ),
        ).first.associate { it.name to it.category }
        assertEquals(TunerCategory.TV, channels["BBC One"])
        assertEquals(TunerCategory.RADIO, channels["BBC Radio 2"])
        assertEquals(TunerCategory.OTHER, channels["50265"])
        assertEquals(TunerCategory.OTHER, channels["Data"])
    }

    @Test
    fun `channels are ordered by number, unnumbered last`() {
        val channels = TunerChannelMapping.map(
            hw0,
            listOf(row(1, "Zed", null), row(2, "BBC Two", "102"), row(3, "BBC One", "101")),
        ).first
        assertEquals(listOf("BBC One", "BBC Two", "Zed"), channels.map { it.name })
        assertEquals(listOf(0, 1, 2), channels.map { it.sortOrder })
        assertNull(channels.last().number)
    }

    @Test
    fun `a duplicated service gets a stable suffix`() {
        val channels = TunerChannelMapping.map(hw0, listOf(row(1, "A", "1", sid = 9), row(2, "A", "2", sid = 9))).first
        assertEquals(listOf("dvb:2.2041.9", "dvb:2.2041.9#2"), channels.map { it.remoteId })
    }

    @Test
    fun `own numbers win, a clashing TV number moves after the highest, and the order follows`() {
        fun ch(id: String, name: String, n: Int?) =
            TunerChannel(id, name, n, "content://android.media.tv/channel/1", TunerCategory.TV, 0)
        val list = listOf(ch("a", "Sky News", 1), ch("b", "BBC One", 101), ch("c", "BBC Two", 102), ch("d", "ITV1", 103), ch("e", "Data", null))
        val out = TunerChannelMapping.applyOwnNumbers(list, mapOf("b" to 1, "c" to 2, "d" to 3))
        assertEquals(listOf("BBC One", "BBC Two", "ITV1", "Sky News", "Data"), out.map { it.name })
        assertEquals(listOf(1, 2, 3, 104, 105), out.map { it.number })
        assertEquals(listOf(0, 1, 2, 3, 4), out.map { it.sortOrder })
        assertEquals(list, TunerChannelMapping.applyOwnNumbers(list, emptyMap()))
    }

    @Test
    fun `a description of Scrambled puts the channel in Encrypted, a free one stays in TV`() {
        val (channels, report) = TunerChannelMapping.map(
            hw0,
            listOf(
                row(1, "BBC One NW HD", "51", description = ";0"),
                row(2, "Sky Atlantic", "314", description = "Scrambled;0"),
                row(3, "ITV1 HD", "53"),
            ),
        )
        assertEquals(listOf(TunerCategory.TV, TunerCategory.TV, TunerCategory.ENCRYPTED), channels.map { it.category })
        assertEquals(1, report.encrypted)
    }
}
