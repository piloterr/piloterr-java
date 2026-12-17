package com.piloterr.params;

import com.piloterr.PiloterrParams;
import com.piloterr.PiloterrSerializationException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Parameters for {@code GET / POST /v2/despegar/ad}.
 *
 * <p>Generated from the Piloterr OpenAPI document. Do not edit by hand.
 */
public final class DespegarAdParams implements PiloterrParams {
  private final Map<String, Object> values;

  private DespegarAdParams(Map<String, Object> values) {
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

  /** Builder for {@link DespegarAdParams}. */
  public static final class Builder {
    private final Map<String, Object> values = new LinkedHashMap<>();

    private Builder() {}

    /** Required. Required. Full Despegar detail URL. */
    public Builder query(String value) {
      values.put("query", value);
      return this;
    }

    /** Optional. Default es-AR. Aliases: es, en, pt, ar. */
    public Builder language(String value) {
      values.put("language", value);
      return this;
    }

    /** Optional. Three letters, for example ARS. Used only when the page does not show a currency. */
    public Builder currency(String value) {
      values.put("currency", value);
      return this;
    }

    /** Optional. Two-letter site code, for example ar. A full URL in query is left unchanged. */
    public Builder country(String value) {
      values.put("country", value);
      return this;
    }

    /** Optional. Default false. true returns {"result": html} instead of JSON. Default: false. */
    public Builder returnPageSource(Boolean value) {
      values.put("return_page_source", value);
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

    /** Validates required parameters and returns the immutable {@link DespegarAdParams}. */
    public DespegarAdParams build() {
      if (values.get("query") == null) {
        throw new PiloterrSerializationException("The \"query\" parameter is required.", "query");
      }
      return new DespegarAdParams(java.util.Collections.unmodifiableMap(new LinkedHashMap<>(values)));
    }
  }
}
