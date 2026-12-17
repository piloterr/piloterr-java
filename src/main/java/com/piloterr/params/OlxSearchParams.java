package com.piloterr.params;

import com.piloterr.PiloterrParams;
import com.piloterr.PiloterrSerializationException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Parameters for {@code GET / POST /v2/olx/search}.
 *
 * <p>Generated from the Piloterr OpenAPI document. Do not edit by hand.
 */
public final class OlxSearchParams implements PiloterrParams {
  private final Map<String, Object> values;

  private OlxSearchParams(Map<String, Object> values) {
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

  /** Builder for {@link OlxSearchParams}. */
  public static final class Builder {
    private final Map<String, Object> values = new LinkedHashMap<>();

    private Builder() {}

    /** Required. Keyword or OLX search URL. */
    public Builder query(String value) {
      values.put("query", value);
      return this;
    }

    /** Country code. Default pl. Ignored when query is a full URL. */
    public Builder region(String value) {
      values.put("region", value);
      return this;
    }

    /** Page number from 1. Page 2 does not repeat page 1 listing ids. */
    public Builder page(Number value) {
      values.put("page", value);
      return this;
    }

    /** OLX Brazil only. Keep listings with one OLX Guarantee benefit. One value at a time. */
    public Builder benefit(String value) {
      values.put("benefit", value);
      return this;
    }

    /** Order of the results. newest puts the latest listings first. Empty keeps the OLX relevance order. */
    public Builder sort(String value) {
      values.put("sort", value);
      return this;
    }

    /** Lowest price in the local currency. OLX Brazil filters whole reais, so decimals round down. */
    public Builder minPrice(Number value) {
      values.put("min_price", value);
      return this;
    }

    /** Highest price in the local currency. OLX Brazil filters whole reais, so decimals round up. Must not be below min_price. */
    public Builder maxPrice(Number value) {
      values.put("max_price", value);
      return this;
    }

    /** When true, return raw HTML. */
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

    /** Validates required parameters and returns the immutable {@link OlxSearchParams}. */
    public OlxSearchParams build() {
      if (values.get("query") == null) {
        throw new PiloterrSerializationException("The \"query\" parameter is required.", "query");
      }
      return new OlxSearchParams(java.util.Collections.unmodifiableMap(new LinkedHashMap<>(values)));
    }
  }
}
