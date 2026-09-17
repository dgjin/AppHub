package dev.apphub.api.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
public class Problems {
    private final ObjectMapper json;

    public Problems(ObjectMapper json) {
        this.json = json;
    }

    public ProblemDetail create(int status, String code, String detail, HttpServletRequest request) {
        ProblemDetail problem = ProblemDetail.forStatus(status);
        problem.setDetail(detail);
        problem.setType(URI.create("urn:apphub:problem:" + code.toLowerCase(java.util.Locale.ROOT)));
        HttpStatus httpStatus = HttpStatus.resolve(status);
        problem.setTitle(httpStatus == null ? "Request failed" : httpStatus.getReasonPhrase());
        // Never echo a query string; it can contain credentials or other secrets.
        problem.setInstance(URI.create(request.getRequestURI()));
        problem.setProperty("code", code);
        problem.setProperty("traceId", TraceIdFilter.traceId(request));
        return problem;
    }

    public void write(HttpServletRequest request, HttpServletResponse response,
                      int status, String code, String detail) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setHeader("Cache-Control", "no-store");
        json.writeValue(response.getOutputStream(), create(status, code, detail, request));
    }
}
