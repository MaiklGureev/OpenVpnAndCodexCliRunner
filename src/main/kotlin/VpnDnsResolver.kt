package ru.gureev

import org.xbill.DNS.ARecord
import org.xbill.DNS.CNAMERecord
import org.xbill.DNS.DClass
import org.xbill.DNS.Flags
import org.xbill.DNS.Message
import org.xbill.DNS.Name
import org.xbill.DNS.Rcode
import org.xbill.DNS.Record
import org.xbill.DNS.Section
import org.xbill.DNS.Type
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.IDN
import java.net.Inet4Address
import java.net.SocketTimeoutException

internal class VpnDnsResolver(
    private val adapter: VpnAdapter,
    private val server: Inet4Address,
) {
    fun resolve(host: String): List<Inet4Address> {
        ipv4Literal(host)?.let { return listOf(it).filter { address -> address.isUnicastTarget() } }
        val ascii = IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES)
        var name = Name.fromString(ascii, Name.root)
        val visited = mutableSetOf<Name>()
        repeat(8) {
            val query = Message.newQuery(Record.newRecord(name, Type.A, DClass.IN))
            val wire = query.toWire()
            val answer = try {
                VpnSocket.connect(adapter, server, 53, udp = true, timeout = 2500).use { socket ->
                    if (socket.send(wire) != wire.size) throw IOException("Incomplete DNS query")
                    val buffer = ByteArray(4096)
                    val response = Message(buffer.copyOf(socket.receive(buffer)))
                    validate(query, response)
                    if (response.header.getFlag(Flags.TC.toInt())) tcp(wire) else response
                }
            } catch (_: SocketTimeoutException) {
                tcp(wire)
            }
            validate(query, answer)
            if (answer.header.getFlag(Flags.TC.toInt())) throw IOException("Truncated DNS response")
            if (answer.rcode != Rcode.NOERROR) throw IOException("DNS ${Rcode.string(answer.rcode)}")
            val records = answer.getSection(Section.ANSWER).filter { it.dClass == DClass.IN }
            val queried = name
            while (true) {
                if (!visited.add(name) || visited.size > 16) throw IOException("DNS alias loop")
                val addresses = records.filterIsInstance<ARecord>().filter { it.name == name }
                    .mapNotNull { it.address as? Inet4Address }.filter { it.isUnicastTarget() }.distinct()
                if (addresses.isNotEmpty()) return addresses
                val alias = records.filterIsInstance<CNAMERecord>().firstOrNull { it.name == name } ?: break
                name = alias.target
                if (records.none { it.name == name }) break
            }
            if (name == queried || name in visited) return emptyList()
        }
        throw IOException("Too many DNS aliases")
    }

    private fun tcp(query: ByteArray): Message =
        VpnSocket.connect(adapter, server, 53, udp = false, timeout = 3500, receiveTimeout = 3500).use { socket ->
            val output = DataOutputStream(socket.output)
            output.writeShort(query.size)
            output.write(query)
            val input = DataInputStream(socket.input)
            val size = input.readUnsignedShort()
            if (size < 12) throw IOException("Invalid DNS response")
            Message(ByteArray(size).also { input.readFully(it) })
        }

    private fun validate(query: Message, response: Message) {
        val expected = query.question
        val actual = response.question
        if (!response.header.getFlag(Flags.QR.toInt()) || response.header.id != query.header.id ||
            actual == null || actual.name != expected.name || actual.type != expected.type || actual.dClass != expected.dClass
        ) {
            throw IOException("DNS response does not match the query")
        }
    }
}
