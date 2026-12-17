package com.piloterr.params;

import com.piloterr.PiloterrParams;
import com.piloterr.PiloterrSerializationException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Parameters for {@code GET / POST /v2/elkjop/search}.
 *
 * <p>Generated from the Piloterr OpenAPI document. Do not edit by hand.
 */
public final class ElkjopSearchParams implements PiloterrParams {
  private final Map<String, Object> values;

  private ElkjopSearchParams(Map<String, Object> values) {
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

  /** Builder for {@link ElkjopSearchParams}. */
  public static final class Builder {
    private final Map<String, Object> values = new LinkedHashMap<>();

    private Builder() {}

    /** Required. Product keyword, or a full search URL on elgiganten.dk, elgiganten.se, or elkjop.no. Default is empty, which is rejected. Example: hovedtelefoner */
    public Builder query(String value) {
      values.put("query", value);
      return this;
    }

    /** Shop region when query is a keyword: dk, se, or no. Default dk. A full URL selects its own shop. Example: dk Default: "dk". */
    public Builder region(String value) {
      values.put("region", value);
      return this;
    }

    /** Results page, starting at 1. Default is the first page, or the page already present in a search URL. Example: 2 */
    public Builder page(Number value) {
      values.put("page", value);
      return this;
    }

    /** Return the page HTML instead of the parsed results. Default false. Example: false */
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

    /** Validates required parameters and returns the immutable {@link ElkjopSearchParams}. */
    public ElkjopSearchParams build() {
      if (values.get("query") == null) {
        throw new PiloterrSerializationException("The \"query\" parameter is required.", "query");
      }
      return new ElkjopSearchParams(java.util.Collections.unmodifiableMap(new LinkedHashMap<>(values)));
    }
  }
}
