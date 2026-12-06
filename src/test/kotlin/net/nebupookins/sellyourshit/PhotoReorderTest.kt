package net.nebupookins.sellyourshit

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PhotoReorderTest {

    private val photos = listOf("a.jpg", "b.jpg", "c.jpg", "d.jpg")

    private fun repoWithItem(): ItemRepository {
        val tmpDir = Files.createTempDirectory("sell-your-shit-reorder").toFile()
        tmpDir.deleteOnExit()
        val now = "2026-01-01T00:00:00Z"
        val item = Item(id = "item-1", rawDescription = "x", createdAt = now, updatedAt = now, photos = photos)
        return ItemRepository(tmpDir).also { it.saveItem(item) }
    }

    private fun reorder(order: List<String>): List<String> {
        val repo = repoWithItem()
        val returned = repo.reorderPhotos("item-1", order)!!.photos
        assertEquals(returned, repo.getItem("item-1")!!.photos, "returned order must match persisted order")
        return returned
    }

    @Test
    fun `full order is applied as given`() {
        assertEquals(listOf("d.jpg", "c.jpg", "b.jpg", "a.jpg"), reorder(photos.reversed()))
    }

    @Test
    fun `photos missing from a stale order are kept, not dropped`() {
        assertEquals(listOf("c.jpg", "a.jpg", "b.jpg", "d.jpg"), reorder(listOf("c.jpg", "a.jpg")))
    }

    @Test
    fun `duplicate and unknown names cannot add or duplicate photos`() {
        assertEquals(
            listOf("b.jpg", "a.jpg", "c.jpg", "d.jpg"),
            reorder(listOf("b.jpg", "ghost.jpg", "b.jpg", "a.jpg", "a.jpg"))
        )
    }

    @Test
    fun `empty order leaves photos unchanged`() {
        assertEquals(photos, reorder(emptyList()))
    }

    @Test
    fun `unknown item returns null`() {
        assertNull(repoWithItem().reorderPhotos("nope", photos))
    }
}
