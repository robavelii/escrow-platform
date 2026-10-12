package et.escrow

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication
class EscrowApplication

fun main(args: Array<String>) {
    runApplication<EscrowApplication>(*args)
}
