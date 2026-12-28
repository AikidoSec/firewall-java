<%@ page import="dev.aikido.agent.wrappers.tomcat.PlainTomcatTest" %>
<% if (PlainTomcatTest.allowJspRender(request, response)) { %>
JSP rendered
<% } %>
