package com.piloterr.params;

import com.piloterr.PiloterrParams;
import com.piloterr.PiloterrSerializationException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Parameters for {@code GET / POST /v2/despegar/flight/search}.
 *
 * <p>Generated from the Piloterr OpenAPI document. Do not edit by hand.
 */
public final class DespegarFlightSearchParams implements PiloterrParams {
  private final Map<String, Object> values;

  private DespegarFlightSearchParams(Map<String, Object> values) {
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

  /** Builder for {@link DespegarFlightSearchParams}. */
  public static final class Builder {
    private final Map<String, Object> values = new LinkedHashMap<>();

    private Builder() {}

    /** Required. IATA pair, city pair, or a Despegar flights URL. The value sent is the code or the page URL. */
    public Builder query(String value) {
      values.put("query", value);
      return this;
    }

    /** Optional. YYYY-MM-DD, today or later. Checked only. The fares still come from the route page. A past date returns 400. */
    public Builder depart(String value) {
      values.put("depart", value);
      return this;
    }

    /** Optional. Send it only together with depart. It must be after depart. It does not switch the page to a dated shop search. */
    public Builder returnDate(String value) {
      values.put("return_date", value);
      return this;
    }

    /** Optional. Must be at least 1. The route page does not filter by passenger count. */
    public Builder adults(Number value) {
      values.put("adults", value);
      return this;
    }

    /** Optional. Default es-AR. Aliases: es, en, pt, ar. */
    public Builder language(String value) {
      values.put("language", value);
      return this;
    }

    /** Optional. Three letters. Used when a fare card does not show a currency. Fallback USD. */
    public Builder currency(String value) {
      values.put("currency", value);
      return this;
    }

    /** Optional. Two-letter site code. The value sent is the code, for example ar. It does not change the proxy. It selects the site and sends the x-locale header. If language is set, language wins for the locale. A full URL in query is left unchanged. Any other code returns 400. */
    public Builder country(String value) {
      values.put("country", value);
      return this;
    }

    /** Optional. Default false. true returns {"result": html} instead of JSON. A Chrome, Brave, or Internet Explorer proxy error is still HTTP 500, and that error page is not returned. Default: false. */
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

    /** Validates required parameters and returns the immutable {@link DespegarFlightSearchParams}. */
    public DespegarFlightSearchParams build() {
      if (values.get("query") == null) {
        throw new PiloterrSerializationException("The \"query\" parameter is required.", "query");
      }
      return new DespegarFlightSearchParams(java.util.Collections.unmodifiableMap(new LinkedHashMap<>(values)));
    }
  }
}
