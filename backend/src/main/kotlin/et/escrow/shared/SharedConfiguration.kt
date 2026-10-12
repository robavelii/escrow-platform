package et.escrow.shared

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
class SharedConfiguration {
    @Bean
    fun ids(): Ids = Ids()
}
