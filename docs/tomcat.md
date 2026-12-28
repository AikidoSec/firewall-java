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

- **Filters:** Protection starts just before Tomcat invokes the first servlet or JSP. If a filter forwards before invoking the servlet chain, Zen reports the original URL and scans query parameters from both the original request and the forward target. Code inside filters, requests handled entirely by filters, and forwards started by a filter after the servlet chain returns are outside scope.
- **Committed responses:** If a filter has already committed the response, Zen can still stop the servlet from running, but it cannot replace the response already sent to the client.
- **Forms:** Body inspection is limited to URL-encoded POST forms up to 2 MiB. Tomcat must parse the form through `getParameter()`, `getParameterValues()`, `getParameterNames()`, or `getParameterMap()` during servlet or JSP handling, including forwards. Forms parsed earlier by filters or read directly through `getReader()` or `getInputStream()` are outside scope. PUT and PATCH still get request metadata inspection.
- **Path input:** Zen does not scan path values such as `getPathInfo()`.
- **Dispatch and Servlet API:** Async dispatch and `javax.servlet` apps are outside scope. Form inspection stops once `startAsync()` is called, even on the original request thread.
- **Endpoint controls:** Endpoint rate limiting, user blocking, and per-user rate limiting are outside scope.
- **Sidequest:** Outside scope for plain Servlet and JSP apps.
