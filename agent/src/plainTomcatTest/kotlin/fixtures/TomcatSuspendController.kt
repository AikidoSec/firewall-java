package fixtures

import jakarta.servlet.http.HttpServletRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.function.Function

@RestController
class TomcatSuspendController(private val scanInputs: Function<Array<String>, ResponseEntity<String>>) {
    @PostMapping("/suspend/{item}")
    suspend fun scan(
        @PathVariable("item") item: String,
        @RequestBody body: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val forwardFinished = request.getAttribute("fixture.forwardFinished") as CountDownLatch
        val target = request.getParameter("target")
        return withContext(Dispatchers.IO) {
            delay(5)
            check(forwardFinished.await(5, TimeUnit.SECONDS)) { "Forward did not return before the coroutine scanned" }
            scanInputs.apply(arrayOf(item, body, target))
        }
    }

    @PostMapping("/suspend-form/{item}")
    suspend fun scanForm(
        @RequestParam("bound") bound: String,
        @PathVariable("item") item: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val forwardFinished = request.getAttribute("fixture.forwardFinished") as CountDownLatch
        return withContext(Dispatchers.IO) {
            delay(5)
            check(forwardFinished.await(5, TimeUnit.SECONDS)) { "Forward did not return before the coroutine scanned" }
            scanInputs.apply(arrayOf(item, request.getParameter("unbound"), bound))
        }
    }
}

fun readFormInsideRunBlocking(request: HttpServletRequest, updateUser: Runnable): String = runBlocking(Dispatchers.IO) {
    updateUser.run()
    request.getParameter("unbound")
}
