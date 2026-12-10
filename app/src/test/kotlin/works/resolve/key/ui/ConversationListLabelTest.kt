package works.resolve.key.ui

import kotlin.test.assertEquals
import org.junit.Test
import works.resolve.key.net.Summary
import works.resolve.key.ui.ConversationListStatus.Attention
import works.resolve.key.ui.ConversationListStatus.Idle
import works.resolve.key.ui.ConversationListStatus.Streaming

class ConversationListLabelTest {
    private val root = Summary(
        id = 1,
        title = "Update the list",
        role = "root",
        cwd = "/home/johan/Projects/key",
        depth = 0,
        streaming = false,
        attention = false,
        inRing = false
    )

    @Test
    fun rootShowsOnlyTheLastDirectoryComponent() {
        assertEquals(ConversationListLabel("key", Idle), root.listLabel())
        assertEquals("key", root.copy(cwd = "/home/johan/Projects/key/").listLabel().name)
        assertEquals("/", root.copy(cwd = "/").listLabel().name)
    }

    @Test
    fun delegatesShowTheirAssignedRolesInsteadOfTheirWorktrees() {
        val researcher = root.copy(role = "researcher", cwd = "/worktrees/scan", depth = 1)
        val worker = root.copy(role = "worker", cwd = "/worktrees/update", depth = 1)
        assertEquals(
            ConversationListLabel("researcher", Streaming),
            researcher.copy(streaming = true).listLabel()
        )
        assertEquals(ConversationListLabel("worker", Idle), worker.listLabel())
    }

    @Test
    fun attentionTakesPrecedenceOverStreamingAndDoesNotDependOnRingMembership() {
        assertEquals(
            ConversationListLabel("key", Streaming),
            root.copy(streaming = true, inRing = true).listLabel()
        )
        assertEquals(ConversationListLabel("key", Idle), root.copy(inRing = true).listLabel())
        assertEquals(
            ConversationListLabel("key", Attention),
            root.copy(attention = true).listLabel()
        )
        assertEquals(
            ConversationListLabel("key", Attention),
            root.copy(attention = true, streaming = true).listLabel()
        )
    }

    @Test
    fun unconfiguredRootKeepsStatusWithoutInventingADirectory() {
        val unconfigured = root.copy(cwd = null)
        assertEquals(ConversationListLabel(null, Idle), unconfigured.listLabel())
        assertEquals(
            ConversationListLabel(null, Attention),
            unconfigured.copy(attention = true).listLabel()
        )
    }
}
