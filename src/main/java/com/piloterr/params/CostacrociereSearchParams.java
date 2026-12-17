package com.piloterr.params;

import com.piloterr.PiloterrParams;
import com.piloterr.PiloterrSerializationException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Parameters for {@code GET / POST /v2/costacrociere/search}.
 *
 * <p>Generated from the Piloterr OpenAPI document. Do not edit by hand.
 */
public final class CostacrociereSearchParams implements PiloterrParams {
  private final Map<String, Object> values;

  private CostacrociereSearchParams(Map<String, Object> values) {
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

  /** Builder for {@link CostacrociereSearchParams}. */
  public static final class Builder {
    private final Map<String, Object> values = new LinkedHashMap<>();

    private Builder() {}

    /** Optional. A keyword such as Savona or Southampton, or a listing URL on costacrociere.it. A port name prefers the embark port. If that market has no departure from the port, the match can be a call. The UK index has no Southampton embarkation, so Southampton matches the call at Southampton | London… */
    public Builder query(String value) {
      values.put("query", value);
      return this;
    }

    /** Market index. One of de_AT, de_DE, en_GB, en_US, es_ES, fr_FR, it_IT, nl_NL. Default it_IT. Default: "it_IT". */
    public Builder locale(String value) {
      values.put("locale", value);
      return this;
    }

    /** Page number, starting at 1. Each page has 20 sailings. Below 1 returns 400. Past the last page returns 404. */
    public Builder page(Number value) {
      values.put("page", value);
      return this;
    }

    /** Return the index payload instead of the parsed sailings. */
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

    /** Validates required parameters and returns the immutable {@link CostacrociereSearchParams}. */
    public CostacrociereSearchParams build() {
      return new CostacrociereSearchParams(java.util.Collections.unmodifiableMap(new LinkedHashMap<>(values)));
    }
  }
}
