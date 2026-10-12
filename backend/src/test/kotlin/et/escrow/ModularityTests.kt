package et.escrow

import org.junit.jupiter.api.Test
import org.springframework.modulith.core.ApplicationModules

class ModularityTests {
    private val modules = ApplicationModules.of(EscrowApplication::class.java)

    @Test
    fun `modules only depend on each other's public API`() {
        modules.verify()
    }
}
