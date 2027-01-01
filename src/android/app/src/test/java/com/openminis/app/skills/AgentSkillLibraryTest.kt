package com.openminis.app.skills

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AgentSkillLibraryTest {
    @get:Rule val directory = TemporaryFolder()

    @Test fun proposalsNeedApprovalAndStaySeparateFromOrdinarySkills() {
        val root = directory.newFolder()
        val lib = AgentSkillLibrary(root)
        assertFalse(lib.propose("User skill", "Compare drafts", "Steps", "s1", listOf("user skill")))
        assertTrue(lib.propose("Compare", "Compare drafts", "Steps and checks", "s1", emptyList()))
        assertNull(lib.select("Compare", emptyList()))
        assertTrue(lib.approve(lib.state.value.drafts.single(), "approved"))
        assertEquals("s1", lib.select("compare", emptyList())?.current?.sourceSession)
        assertNull(lib.select("Compare", listOf("COMPARE")))
        assertEquals("Compare", lib.search("drafts", emptyList()).single().name)
        assertEquals(lib.state.value, AgentSkillLibrary(root).state.value)
    }

    @Test fun pauseDoesNotStopReuseAndRollbackCreatesAnotherRevision() {
        val lib = AgentSkillLibrary(directory.newFolder())
        assertTrue(lib.propose("Outline", "Review an outline", "first", "session", emptyList()))
        assertTrue(lib.approve(lib.state.value.drafts.single(), "approved"))
        val id = lib.state.value.skills.single().id
        assertTrue(lib.save("Outline", "Review an outline", "second", "edit", id))
        assertTrue(lib.setPaused(true))
        assertFalse(lib.propose("New", "New outline", "body", "session", emptyList()))
        assertEquals("second", lib.select("Outline", emptyList())?.current?.body)
        assertTrue(lib.rollback(id, 1, "rollback"))
        assertEquals(listOf("first", "second", "first"), lib.state.value.skills.single().history.map { it.body })
        assertTrue(lib.setArchived(id, true))
        assertNull(lib.select("Outline", emptyList()))
    }

    @Test fun malformedCommandsDoNotFallThroughAndOrdinaryChatDoes() {
        assertEquals(AgentSkillCommand.Invalid, AgentSkillCommand.parse("/agent-skill Outline"))
        assertEquals(AgentSkillCommand.Use("Outline", "write an outline"), AgentSkillCommand.parse("/agent-skill Outline | write an outline"))
        assertEquals(AgentSkillCommand.Search("drafts"), AgentSkillCommand.parse("/agent-skills drafts"))
        assertNull(AgentSkillCommand.parse("write an outline"))
    }
}
