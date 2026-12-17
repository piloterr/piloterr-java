package com.piloterr.params;

import com.piloterr.PiloterrParams;
import com.piloterr.PiloterrSerializationException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Parameters for {@code GET / POST /v2/tiktok/post/info}.
 *
 * <p>Generated from the Piloterr OpenAPI document. Do not edit by hand.
 */
public final class TiktokPostInfoParams implements PiloterrParams {
  private final Map<String, Object> values;

  private TiktokPostInfoParams(Map<String, Object> values) {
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

  /** Builder for {@link TiktokPostInfoParams}. */
  public static final class Builder {
    private final Map<String, Object> values = new LinkedHashMap<>();

    private Builder() {}

    /** Required. Full video URL on tiktok.com, /&#64;handle/video/{id}. A profile URL belongs on /v2/tiktok/user/info. Default is empty, which is rejected. Example: https://www.tiktok.com/&#64;oddanimalspecimens/video/7198206283571285294 */
    public Builder query(String value) {
      values.put("query", value);
      return this;
    }

    /** Return the page HTML instead of the parsed video. Default false. Example: false */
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

    /** Validates required parameters and returns the immutable {@link TiktokPostInfoParams}. */
    public TiktokPostInfoParams build() {
      if (values.get("query") == null) {
        throw new PiloterrSerializationException("The \"query\" parameter is required.", "query");
      }
      return new TiktokPostInfoParams(java.util.Collections.unmodifiableMap(new LinkedHashMap<>(values)));
    }
  }
}
