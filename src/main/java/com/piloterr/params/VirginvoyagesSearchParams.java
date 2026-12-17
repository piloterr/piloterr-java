package com.piloterr.params;

import com.piloterr.PiloterrParams;
import com.piloterr.PiloterrSerializationException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Parameters for {@code GET / POST /v2/virginvoyages/search}.
 *
 * <p>Generated from the Piloterr OpenAPI document. Do not edit by hand.
 */
public final class VirginvoyagesSearchParams implements PiloterrParams {
  private final Map<String, Object> values;

  private VirginvoyagesSearchParams(Map<String, Object> values) {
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

  /** Builder for {@link VirginvoyagesSearchParams}. */
  public static final class Builder {
    private final Map<String, Object> values = new LinkedHashMap<>();

    private Builder() {}

    /** Optional. Keyword such as Key West or Caribbean, a package code such as 4NKW, or a virginvoyages.com voyage planner URL. Caribbean matches the region even when the title does not say it. An itinerary URL belongs on the sailing endpoint. */
    public Builder query(String value) {
      values.put("query", value);
      return this;
    }

    /** Optional. Page number starting at 1. Each page returns 20 sailings. pagination.next points at the next page, or is null on the last page. */
    public Builder page(Number value) {
      values.put("page", value);
      return this;
    }

    /** Optional. USD, GBP, AUD, CAD, EUR, or NZD. Empty keeps the visitor market. USD is en_US, GBP is en_GB, AUD is en_AU, CAD is en_CA, EUR is it_IT. */
    public Builder currency(String value) {
      values.put("currency", value);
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

    /** Validates required parameters and returns the immutable {@link VirginvoyagesSearchParams}. */
    public VirginvoyagesSearchParams build() {
      return new VirginvoyagesSearchParams(java.util.Collections.unmodifiableMap(new LinkedHashMap<>(values)));
    }
  }
}
