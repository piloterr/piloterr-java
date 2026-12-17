package com.piloterr.params;

import com.piloterr.PiloterrParams;
import com.piloterr.PiloterrSerializationException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Parameters for {@code GET / POST /v2/despegar/hotel/rooms}.
 *
 * <p>Generated from the Piloterr OpenAPI document. Do not edit by hand.
 */
public final class DespegarHotelRoomsParams implements PiloterrParams {
  private final Map<String, Object> values;

  private DespegarHotelRoomsParams(Map<String, Object> values) {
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

  /** Builder for {@link DespegarHotelRoomsParams}. */
  public static final class Builder {
    private final Map<String, Object> values = new LinkedHashMap<>();

    private Builder() {}

    /** Required. Required. Despegar detail URL, or the numeric hotel id. The value sent is the URL or the id, not an API URL. */
    public Builder query(String value) {
      values.put("query", value);
      return this;
    }

    /** Required when query is a hotel id. YYYY-MM-DD, today or later. Send it with check_out. */
    public Builder checkIn(String value) {
      values.put("check_in", value);
      return this;
    }

    /** Required when query is a hotel id. YYYY-MM-DD, after check_in. */
    public Builder checkOut(String value) {
      values.put("check_out", value);
      return this;
    }

    /** Optional. Default 2. Used when query is a hotel id. The detail URL already contains the occupancy. Default: 2. */
    public Builder adults(Number value) {
      values.put("adults", value);
      return this;
    }

    /** Optional. Two-letter site code, for example ar. It does not change the proxy and does not rewrite a detail URL. When query is only a hotel id, ar uses despegar.com.ar and mx uses despegar.com.mx. Any other code returns 400. */
    public Builder country(String value) {
      values.put("country", value);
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

    /** Validates required parameters and returns the immutable {@link DespegarHotelRoomsParams}. */
    public DespegarHotelRoomsParams build() {
      if (values.get("query") == null) {
        throw new PiloterrSerializationException("The \"query\" parameter is required.", "query");
      }
      return new DespegarHotelRoomsParams(java.util.Collections.unmodifiableMap(new LinkedHashMap<>(values)));
    }
  }
}
