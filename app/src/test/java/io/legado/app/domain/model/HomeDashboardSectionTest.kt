package io.legado.app.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class HomeDashboardSectionTest {
    @Test
    fun `NAS visibility survives legacy header migration`() {
        assertEquals(
            setOf(HomeDashboardSection.NasLibrary),
            HomeDashboardSection.fromStorage("nas_library,dimensional_bookshelf"),
        )
    }

    @Test
    fun `default and invalid stored settings do not enable optional modules`() {
        assertFalse(HomeDashboardSection.NasLibrary in DEFAULT_HOME_DASHBOARD_SECTIONS)
        assertEquals(DEFAULT_HOME_DASHBOARD_SECTIONS, HomeDashboardSection.fromStorage("unknown"))
    }

    @Test
    fun `legacy header alone does not enable other dashboard sections`() {
        assertEquals(emptySet<HomeDashboardSection>(), HomeDashboardSection.fromStorage("dimensional_bookshelf"))
    }

    @Test
    fun `an explicitly empty saved selection stays empty`() {
        assertEquals(emptySet<HomeDashboardSection>(), HomeDashboardSection.fromStorage(""))
    }
}
