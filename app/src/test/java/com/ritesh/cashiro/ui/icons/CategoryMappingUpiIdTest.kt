import com.ritesh.cashiro.presentation.common.icons.CategoryMapping
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CategoryMappingUpiIdTest {

    @Test
    fun `maps payee UPI handle to category`() {
        assertEquals(
            "Shopping",
            CategoryMapping.getCategoryFromUpiId("UPI/DR/123456789012/UNKNOWN/BANK/uniqlo@axl/order//ref")
        )
        assertEquals("Shopping", CategoryMapping.getCategoryFromUpiId("Rs.500 paid to uniqlo.store@ybl."))
    }

    @Test
    fun `skips generic payment app handles and unknown handles`() {
        assertNull(CategoryMapping.getCategoryFromUpiId("Paid via paytm@paytm"))
        assertNull(CategoryMapping.getCategoryFromUpiId("Paid to someperson123@okaxis"))
    }

    @Test
    fun `ignores email addresses and blank text`() {
        assertNull(CategoryMapping.getCategoryFromUpiId("Write to uniqlo@example.com for help"))
        assertNull(CategoryMapping.getCategoryFromUpiId(null))
        assertNull(CategoryMapping.getCategoryFromUpiId(""))
    }
}
