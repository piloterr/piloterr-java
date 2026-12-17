package com.piloterr.params;

import com.piloterr.PiloterrParams;
import com.piloterr.PiloterrSerializationException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Parameters for {@code GET / POST /v2/msc/search}.
 *
 * <p>Generated from the Piloterr OpenAPI document. Do not edit by hand.
 */
public final class MscSearchParams implements PiloterrParams {
  private final Map<String, Object> values;

  private MscSearchParams(Map<String, Object> values) {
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

  /** Builder for {@link MscSearchParams}. */
  public static final class Builder {
    private final Map<String, Object> values = new LinkedHashMap<>();

    private Builder() {}

    /** Empty opens the market search. A full https URL must stay on that market host and on a /search path. Any other value returns 400. */
    public Builder query(String value) {
      values.put("query", value);
      return this;
    }

    /** Result page, starting at 1. The site reads ?page=. Zero or a negative value returns 400. */
    public Builder page(Number value) {
      values.put("page", value);
      return this;
    }

    /** Market when query is empty. en_US is the default. Also en_GB, fr_FR, de_DE, de_AT, es_ES and it_IT. A URL on another MSC host returns 400 when locale names a different market. An unknown value returns 400. */
    public Builder locale(String value) {
      values.put("locale", value);
      return this;
    }

    /** Return the rendered HTML instead of the parsed listing. */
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

    /** Validates required parameters and returns the immutable {@link MscSearchParams}. */
    public MscSearchParams build() {
      return new MscSearchParams(java.util.Collections.unmodifiableMap(new LinkedHashMap<>(values)));
    }
  }
}
