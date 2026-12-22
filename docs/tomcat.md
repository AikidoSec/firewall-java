# Setting up Apache Tomcat

Follow the [normal installation instructions for the Java agent](../README.md#installation). Add the agent to the JVM that runs Tomcat. Plain Servlet and JSP apps do not need a Zen filter, changes to `web.xml`, or Zen JARs in the WAR.

> This integration covers synchronous Jakarta Servlet and JSP requests on Tomcat 10.0.x, 10.1.x, and 11.0.x. Zen uses request metadata for detection and blocking. Request-body inspection, async dispatch, and `javax.servlet` apps are outside this coverage.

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

## Rate-limiting

Endpoint rate limiting is outside the scope of the plain Servlet and JSP integration.

## Setting a user

Setting a user for user blocking or per-user rate limiting is outside the scope of the plain Servlet and JSP integration.
