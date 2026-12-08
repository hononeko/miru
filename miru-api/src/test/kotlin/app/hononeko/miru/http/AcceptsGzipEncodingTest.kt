package app.hononeko.miru.http

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class AcceptsGzipEncodingTest :
    FunSpec({
        test("acceptsGzipEncoding follows RFC 9110 quality values and explicit q=0 rejection") {
            acceptsGzipEncoding(null) shouldBe false
            acceptsGzipEncoding("") shouldBe false
            acceptsGzipEncoding("deflate") shouldBe false
            acceptsGzipEncoding("gzip, deflate, br") shouldBe true
            acceptsGzipEncoding("br, x-gzip;q=0.5") shouldBe true
            acceptsGzipEncoding("*") shouldBe true
            acceptsGzipEncoding("gzip;q=0") shouldBe false
            acceptsGzipEncoding("gzip;q=0, *;q=1") shouldBe false
            acceptsGzipEncoding("gzip;q=invalid") shouldBe false
        }
    })
