# Setting up Apache Tomcat

Follow the [normal installation instructions for the Java agent](../README.md#installation). Add the agent to the JVM that runs Tomcat. Plain Servlet and JSP apps do not need a Zen filter, changes to `web.xml`, or Zen JARs in the WAR.

## Adding the agent to Tomcat

If you use Tomcat's startup scripts on Linux or macOS, add the following to `$CATALINA_BASE/bin/setenv.sh`. If you haven't set `CATALINA_BASE` separately, use the `bin` directory in your Tomcat installation.

```sh
export CATALINA_OPTS="$CATALINA_OPTS -javaagent:/opt/zen/agent.jar"
```

On Windows, use `%CATALINA_BASE%\bin\setenv.bat`:

```bat
set "CATALINA_OPTS=%CATALINA_OPTS% -javaagent:C:\zen\agent.jar"
```

If Tomcat runs as a service, add the flag to the service's JVM options. For embedded Tomcat packaged as an executable JAR, put the flag before `-jar` in your application's Java command. Use the absolute path to your `agent.jar` in either case.

Restart Tomcat and look for `Instrumentation installed.` in the startup logs at info level. See [dashboard reporting](../README.md#reporting-to-your-aikido-security-dashboard) and [blocking mode](../README.md#running-in-production-blocking-mode) to configure Zen for your deployment.

## Limitations

- **Filters:** Tomcat coverage starts at the application filter chain. Requests owned by Spring MVC, Spring WebFlux, or Javalin follow the framework integration's coverage.
- **Committed responses:** Zen can still stop a blocked operation, but it cannot replace a response already sent to the client.
- **Request bodies and path input:** For plain Servlet and JSP code, Zen inspects URL-encoded POST values that Tomcat retains when the application triggers parameter parsing, including values retained after a parse error. Forms over 2 MiB, forms parsed before the application filter chain, and bodies read directly through `getReader()` or `getInputStream()` are outside scope. Plain Servlet path values such as `getPathInfo()` are outside scope.
- **Dispatch and Servlet API:** Tomcat request capture is limited to synchronous Jakarta Servlet dispatch. Supported executor tasks can use request inputs collected before submission. Kotlin coroutines share the request context and retain forward query parameters across suspension. `javax.servlet` apps are outside scope for the Tomcat integration.
- **Endpoint controls:** The Tomcat integration does not automatically enforce endpoint rate limits or user blocking.
- **Sidequest:** Outside scope for plain Servlet and JSP apps.
