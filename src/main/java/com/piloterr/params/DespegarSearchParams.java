package com.piloterr.params;

import com.piloterr.PiloterrParams;
import com.piloterr.PiloterrSerializationException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Parameters for {@code GET / POST /v2/despegar/search}.
 *
 * <p>Generated from the Piloterr OpenAPI document. Do not edit by hand.
 */
public final class DespegarSearchParams implements PiloterrParams {
  private final Map<String, Object> values;

  private DespegarSearchParams(Map<String, Object> values) {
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

  /** Builder for {@link DespegarSearchParams}. */
  public static final class Builder {
    private final Map<String, Object> values = new LinkedHashMap<>();

    private Builder() {}

    /** Required. Required. City name, or a Despegar accommodations URL. The value sent is the city or the page URL, not an API URL. */
    public Builder query(String value) {
      values.put("query", value);
      return this;
    }

    /** Optional. YYYY-MM-DD, today or later. Send it only together with check_out. */
    public Builder checkIn(String value) {
      values.put("check_in", value);
      return this;
    }

    /** Optional. Must be after check_in when both are set. */
    public Builder checkOut(String value) {
      values.put("check_out", value);
      return this;
    }

    /** Optional. Default 2. Must be at least 1. Default: 2. */
    public Builder adults(Number value) {
      values.put("adults", value);
      return this;
    }

    /** Optional. Default 0. Default: 0. */
    public Builder children(Number value) {
      values.put("children", value);
      return this;
    }

    /** Optional. Comma-separated ages, one per child. If children is set and this is empty, each child is 8. */
    public Builder childrenAges(String value) {
      values.put("children_ages", value);
      return this;
    }

    /** Optional. Keep hotels whose star count is exactly this value: 1, 2, 3, 4 or 5. Empty keeps every hotel on the page. */
    public Builder stars(String value) {
      values.put("stars", value);
      return this;
    }

    /** Optional. Three letters, for example ARS. Used only when the card does not show a currency. It is not added to the URL. Prices on despegar.com.ar are usually ARS. */
    public Builder currency(String value) {
      values.put("currency", value);
      return this;
    }

    /** Optional. price, review_score, or rating. Empty keeps the page order. Other values are ignored. */
    public Builder sortBy(String value) {
      values.put("sort_by", value);
      return this;
    }

    /** Optional. Keep only the first N hotels of this page. Empty returns the full page, up to 21. There is no default of 20. */
    public Builder maxResults(Number value) {
      values.put("max_results", value);
      return this;
    }

    /** Optional. Page number. Despegar returns up to 21 hotels per page. Default 1. Default: 1. */
    public Builder page(Number value) {
      values.put("page", value);
      return this;
    }

    /** Optional. Default es-AR. Aliases: es, en, pt, ar. Unknown code returns 400. If set, it wins over the locale implied by country. */
    public Builder language(String value) {
      values.put("language", value);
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

    /** Validates required parameters and returns the immutable {@link DespegarSearchParams}. */
    public DespegarSearchParams build() {
      if (values.get("query") == null) {
        throw new PiloterrSerializationException("The \"query\" parameter is required.", "query");
      }
      return new DespegarSearchParams(java.util.Collections.unmodifiableMap(new LinkedHashMap<>(values)));
    }
  }
}
