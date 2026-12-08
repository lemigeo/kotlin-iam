package com.lemigeo.iam

import com.lemigeo.iam.config.IamProperties
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication

@SpringBootApplication
@EnableConfigurationProperties(IamProperties::class)
class Application

fun main(args: Array<String>) {
    runApplication<Application>(*args)
}
