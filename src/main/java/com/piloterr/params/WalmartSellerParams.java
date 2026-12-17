package com.piloterr.params;

import com.piloterr.PiloterrParams;
import com.piloterr.PiloterrSerializationException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Parameters for {@code GET / POST /v2/walmart/seller}.
 *
 * <p>Generated from the Piloterr OpenAPI document. Do not edit by hand.
 */
public final class WalmartSellerParams implements PiloterrParams {
  private final Map<String, Object> values;

  private WalmartSellerParams(Map<String, Object> values) {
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

  /** Builder for {@link WalmartSellerParams}. */
  public static final class Builder {
    private final Map<String, Object> values = new LinkedHashMap<>();

    private Builder() {}

    /** Required. Catalog seller id or seller URL. */
    public Builder query(String value) {
      values.put("query", value);
      return this;
    }

    /** Page number, starting at 1. */
    public Builder page(Number value) {
      values.put("page", value);
      return this;
    }

    /** Product sort. */
    public Builder sort(String value) {
      values.put("sort", value);
      return this;
    }

    /** Attribute filter. Separate pairs with ||. */
    public Builder facet(String value) {
      values.put("facet", value);
      return this;
    }

    /** When true, return {"result": html} instead of the parsed seller. */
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

    /** Validates required parameters and returns the immutable {@link WalmartSellerParams}. */
    public WalmartSellerParams build() {
      if (values.get("query") == null) {
        throw new PiloterrSerializationException("The \"query\" parameter is required.", "query");
      }
      return new WalmartSellerParams(java.util.Collections.unmodifiableMap(new LinkedHashMap<>(values)));
    }
  }
}
