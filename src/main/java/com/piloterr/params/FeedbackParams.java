package com.piloterr.params;

import com.piloterr.PiloterrParams;
import com.piloterr.PiloterrSerializationException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Parameters for {@code POST /v2/feedback}.
 *
 * <p>Generated from the Piloterr OpenAPI document. Do not edit by hand.
 */
public final class FeedbackParams implements PiloterrParams {
  private final Map<String, Object> values;

  private FeedbackParams(Map<String, Object> values) {
    this.values = values;
  }

  /** Returns a new builder. */
  public static Builder builder() {
    return new Builder();
  }

  @Override
  public Map<String, Object> toMap() {
    return values;
  }

  /** Builder for {@link FeedbackParams}. */
  public static final class Builder {
    private final Map<String, Object> values = new LinkedHashMap<>();

    private Builder() {}

    /** Required. What happened, what you expected instead, and how to reproduce it. Plain text. */
    public Builder message(String value) {
      values.put("message", value);
      return this;
    }

    /** A one-line summary. Defaults to the message's first line. */
    public Builder title(String value) {
      values.put("title", value);
      return this;
    }

    /** bug: an error or a crash; wrong_data / missing_data: the answer is wrong or incomplete; docs_mismatch: the API does not do what the docs say; friction: it works but is hard to use; feature_request: something you need. Allowed values: bug, wrong_data, missing_data, docs_mismatch, friction, feature_request, other. Default: "other". */
    public Builder category(String value) {
      values.put("category", value);
      return this;
    }

    /** How much it blocks you: critical, you cannot work at all; high, a main task fails; medium, a workaround exists; low, a detail. Allowed values: low, medium, high, critical. Default: "medium". */
    public Builder severity(String value) {
      values.put("severity", value);
      return this;
    }

    /** The API path concerned, e.g. /v2/google/search. The query string is dropped. */
    public Builder endpoint(String value) {
      values.put("endpoint", value);
      return this;
    }

    /** The id of a failed call or job, when you have one. */
    public Builder requestId(String value) {
      values.put("request_id", value);
      return this;
    }

    /** Who is reporting: your name, vendor, version and model. */
    public Builder agent(Map<String, Object> value) {
      values.put("agent", value);
      return this;
    }

    /** What you saw: the HTTP answer, the request you sent, a log, the steps to reproduce. Secrets are removed before it is stored. */
    public Builder evidence(List<Map<String, Object>> value) {
      values.put("evidence", value);
      return this;
    }

    /** Comma-separated list of fields to keep in the response, with dot notation for nested fields (e.g. name,location.city). Does not change the credit cost. */
    public Builder fields(String value) {
      values.put("fields", value);
      return this;
    }

    /** Process the request asynchronously: the response is a job_id to poll on /v1/jobs/{id} (see waitForJob). Default: false. */
    public Builder isAsync(Boolean value) {
      values.put("is_async", value);
      return this;
    }

    /** Return HTTP 200 even when an error occurs; the error is then in the response body. Default: false. */
    public Builder softFail(Boolean value) {
      values.put("soft_fail", value);
      return this;
    }

    /** Validates required parameters and returns the immutable {@link FeedbackParams}. */
    public FeedbackParams build() {
      if (values.get("message") == null) {
        throw new PiloterrSerializationException("The \"message\" parameter is required.", "message");
      }
      return new FeedbackParams(java.util.Collections.unmodifiableMap(new LinkedHashMap<>(values)));
    }
  }
}
