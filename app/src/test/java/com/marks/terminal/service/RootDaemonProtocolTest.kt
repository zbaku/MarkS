package com.marks.terminal.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RootDaemonProtocolTest {
    @Test
    fun parseSessionLine_parsesAliveExitedAndSignaledV2Rows() {
        val aliveLine = "SESSION 3 550e8400-e29b-41d4-a716-446655440000 4120 96 32 1 0 0 8192 ~/work — vim"
        val alive = RootDaemonManager.parseSessionLine(aliveLine)
        assertNotNull(alive)
        assertEquals(3, alive!!.id)
        assertEquals("550e8400-e29b-41d4-a716-446655440000", alive.uuid)
        assertEquals(4120, alive.pid)
        assertEquals(96, alive.cols)
        assertEquals(32, alive.rows)
        assertTrue(alive.alive)
        assertEquals(0, alive.exitCode)
        assertEquals(0, alive.exitSig)
        assertEquals(8192L, alive.byteSeq)
        assertEquals("~/work — vim", alive.title)

        val exitedLine = "SESSION 4 11111111-2222-4333-8444-555555555555 4121 80 24 0 127 0 65536 bash"
        val exited = RootDaemonManager.parseSessionLine(exitedLine)
        assertNotNull(exited)
        assertFalse(exited!!.alive)
        assertEquals(127, exited.exitCode)
        assertEquals(0, exited.exitSig)
        assertEquals(65536L, exited.byteSeq)

        val signaledLine = "SESSION 5 aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee 4122 80 24 0 137 9 1048576 python3"
        val signaled = RootDaemonManager.parseSessionLine(signaledLine)
        assertNotNull(signaled)
        assertFalse(signaled!!.alive)
        assertEquals(137, signaled.exitCode)
        assertEquals(9, signaled.exitSig)
        assertEquals(1048576L, signaled.byteSeq)
        assertEquals("python3", signaled.title)
    }

    @Test
    fun parseSessionLine_rejectsMalformedRows() {
        assertNull(RootDaemonManager.parseSessionLine("END"))
        assertNull(RootDaemonManager.parseSessionLine("SESSION broken"))
        assertNull(RootDaemonManager.parseSessionLine("SESSION notAnInt uuid 1 80 24 1 0 0 0 bash"))
    }

    @Test
    fun parseVersionResponse_distinguishesV2V1AndUnreachable() {
        assertEquals(2, RootDaemonManager.parseVersionResponse("VERSION 2"))
        assertEquals(3, RootDaemonManager.parseVersionResponse("VERSION 3"))
        assertEquals(1, RootDaemonManager.parseVersionResponse("ERR unknown"))
        assertEquals(0, RootDaemonManager.parseVersionResponse(null))
        assertEquals(0, RootDaemonManager.parseVersionResponse(""))
        assertFalse(RootDaemonManager.needsDaemonUpgrade(2))
        assertTrue(RootDaemonManager.needsDaemonUpgrade(1))
        assertFalse(RootDaemonManager.needsDaemonUpgrade(0))
    }

    @Test
    fun parseNewSessionResponse_parsesIdAndUuid() {
        val v2 = RootDaemonManager.parseNewSessionResponse("OK 7 550e8400-e29b-41d4-a716-446655440000")
        assertNotNull(v2)
        assertEquals(7, v2!!.id)
        assertEquals("550e8400-e29b-41d4-a716-446655440000", v2.uuid)

        val legacy = RootDaemonManager.parseNewSessionResponse("OK 9")
        assertNotNull(legacy)
        assertEquals(9, legacy!!.id)
        assertEquals("", legacy.uuid)

        assertNull(RootDaemonManager.parseNewSessionResponse("ERR spawn"))
    }

    @Test
    fun parseForegroundInfo_extractsCwdCmdlineAndProcessName() {
        val fg = RootDaemonManager.parseForegroundInfo("OK /sdcard/Claude/03-代码项目/MarkS\t/usr/bin/python3 -m http.server")
        assertNotNull(fg)
        assertEquals("/sdcard/Claude/03-代码项目/MarkS", fg!!.cwd)
        assertEquals("/usr/bin/python3 -m http.server", fg.cmdline)
        assertEquals("python3", fg.processName)

        val bashFg = RootDaemonManager.parseForegroundInfo("OK /root\t-bash")
        assertNotNull(bashFg)
        assertEquals("/root", bashFg!!.cwd)
        assertEquals("bash", bashFg.processName)

        assertNull(RootDaemonManager.parseForegroundInfo("ERR fginfo"))
        assertNull(RootDaemonManager.parseForegroundInfo(null))
    }

    @Test
    fun parseForegroundInfo_extractsInterpreterScriptName() {
        val codebuddy = RootDaemonManager.parseForegroundInfo("OK /root\tnode /usr/local/bin/codebuddy")
        assertEquals("codebuddy", codebuddy?.processName)

        val codebuddyWithFlags = RootDaemonManager.parseForegroundInfo(
            "OK /root\t/usr/bin/node --max-old-space-size=4096 /usr/local/lib/node_modules/@tencent-ai/codebuddy-code/bin/codebuddy --resume",
        )
        assertEquals("codebuddy", codebuddyWithFlags?.processName)

        val genericEntry = RootDaemonManager.parseForegroundInfo(
            "OK /root\tnode /usr/local/lib/node_modules/@anthropic-ai/claude-code/dist/cli.js",
        )
        assertEquals("claude-code", genericEntry?.processName)

        val envWrapped = RootDaemonManager.parseForegroundInfo(
            "OK /root\t/usr/bin/env NODE_ENV=production node /usr/local/bin/codebuddy",
        )
        assertEquals("codebuddy", envWrapped?.processName)

        val pyScript = RootDaemonManager.parseForegroundInfo("OK /root\tpython3 /root/train.py --epochs 5")
        assertEquals("train.py", pyScript?.processName)

        val shScript = RootDaemonManager.parseForegroundInfo("OK /root\tbash /tmp/deploy.sh")
        assertEquals("deploy.sh", shScript?.processName)

        val nodeEval = RootDaemonManager.parseForegroundInfo("OK /root\tnode -e console.log(1)")
        assertEquals("node", nodeEval?.processName)

        val nodeRepl = RootDaemonManager.parseForegroundInfo("OK /root\tnode")
        assertEquals("node", nodeRepl?.processName)
    }

    @Test
    fun parseHealthResponse_decodesDaemonJsonFields() {
        val health = RootDaemonManager.parseHealthResponse(
            """OK {"proto":2,"pid":1234,"holderPid":1235,"sessions":3,"alive":2,"nsOk":true}""",
        )
        assertNotNull(health)
        assertEquals(2, health!!.protoVersion)
        assertEquals(1234, health.pid)
        assertEquals(1235, health.holderPid)
        assertEquals(3, health.sessions)
        assertEquals(2, health.aliveSessions)
        assertTrue(health.nsOk)

        assertNull(RootDaemonManager.parseHealthResponse("ERR unknown"))
    }
}
