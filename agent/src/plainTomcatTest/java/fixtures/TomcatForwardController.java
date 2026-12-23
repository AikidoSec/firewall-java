package fixtures;

import dev.aikido.agent.wrappers.tomcat.PlainTomcatTest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;

@Controller
public class TomcatForwardController {
    @PostMapping("/probe/{item}")
    public void probe(@PathVariable("item") String item, @RequestBody String body, HttpServletResponse response) {
        PlainTomcatTest.scanForwardedInput(response, "spring-controller", item, body);
    }

    @PostMapping("/callable/{item}")
    public Callable<ResponseEntity<String>> callable(
            @PathVariable("item") String item, @RequestBody String body, HttpServletRequest request) {
        return asyncScan(request, item, body);
    }

    @PostMapping("/executor/{item}")
    public CompletableFuture<ResponseEntity<String>> executor(
            @PathVariable("item") String item, @RequestBody String body, HttpServletRequest request) {
        var task = asyncScan(request, item, body);
        return CompletableFuture.supplyAsync(() -> {
            try {
                return task.call();
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        });
    }

    private Callable<ResponseEntity<String>> asyncScan(HttpServletRequest request, String item, String body) {
        var forwardFinished = (CountDownLatch) request.getAttribute("fixture.forwardFinished");
        String targetQuery = request.getParameter("target");
        return () -> {
            if (!forwardFinished.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Forward did not return before the worker scanned");
            }
            return PlainTomcatTest.scanAsyncForwardedInput(item, body, targetQuery);
        };
    }

    @PostMapping("/bound-form")
    public void boundForm(
            @RequestParam("sample") List<String> sample,
            @RequestParam("bound") String bound,
            HttpServletResponse response)
            throws IOException {
        PlainTomcatTest.scanBoundForm(sample, bound, response);
    }
}
