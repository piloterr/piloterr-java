package com.piloterr.params;

import com.piloterr.PiloterrParams;
import com.piloterr.PiloterrSerializationException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Parameters for {@code GET / POST /v2/virginvoyages/sailing}.
 *
 * <p>Generated from the Piloterr OpenAPI document. Do not edit by hand.
 */
public final class VirginvoyagesSailingParams implements PiloterrParams {
  private final Map<String, Object> values;

  private VirginvoyagesSailingParams(Map<String, Object> values) {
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

  /** Builder for {@link VirginvoyagesSailingParams}. */
  public static final class Builder {
    private final Map<String, Object> values = new LinkedHashMap<>();

    private Builder() {}

    /** Required. Required. Itinerary URL, pre-checkout URL, package code such as 4NKW, or voyage id. */
    public Builder query(String value) {
      values.put("query", value);
      return this;
    }

    /** Optional. USD, GBP, AUD, CAD, EUR, or NZD. Empty keeps the visitor market. Use the same value as on search. USD is en_US, GBP is en_GB, AUD is en_AU, CAD is en_CA, EUR is it_IT. */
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

    /** Validates required parameters and returns the immutable {@link VirginvoyagesSailingParams}. */
    public VirginvoyagesSailingParams build() {
      if (values.get("query") == null) {
        throw new PiloterrSerializationException("The \"query\" parameter is required.", "query");
      }
      return new VirginvoyagesSailingParams(java.util.Collections.unmodifiableMap(new LinkedHashMap<>(values)));
    }
  }
}
