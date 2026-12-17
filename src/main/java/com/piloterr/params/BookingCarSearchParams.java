package com.piloterr.params;

import com.piloterr.PiloterrParams;
import com.piloterr.PiloterrSerializationException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Parameters for {@code GET / POST /v2/booking/car/search}.
 *
 * <p>Generated from the Piloterr OpenAPI document. Do not edit by hand.
 */
public final class BookingCarSearchParams implements PiloterrParams {
  private final Map<String, Object> values;

  private BookingCarSearchParams(Map<String, Object> values) {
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

  /** Builder for {@link BookingCarSearchParams}. */
  public static final class Builder {
    private final Map<String, Object> values = new LinkedHashMap<>();

    private Builder() {}

    /** Required. Required. City name or a Booking cars URL. The value sent is the city or the page URL. */
    public Builder query(String value) {
      values.put("query", value);
      return this;
    }

    /** Optional. Send only together with drop_off. */
    public Builder pickUp(String value) {
      values.put("pick_up", value);
      return this;
    }

    /** Optional. Required only when pick_up is set, and it must be after pick_up. */
    public Builder dropOff(String value) {
      values.put("drop_off", value);
      return this;
    }

    /** Optional. Default en-gb. */
    public Builder language(String value) {
      values.put("language", value);
      return this;
    }

    /** Optional. Default USD. */
    public Builder currency(String value) {
      values.put("currency", value);
      return this;
    }

    /** Optional. Default 1. Default: 1. */
    public Builder page(Number value) {
      values.put("page", value);
      return this;
    }

    /** Optional. Two-letter market code. The value sent is the code, for example ar. It does not change the proxy. Booking sets the cookie explicit_language_preference and the Accept-Language header. If language is empty, this also sets the page language. A URL in query is not rewritten. Any other code re… */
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

    /** Validates required parameters and returns the immutable {@link BookingCarSearchParams}. */
    public BookingCarSearchParams build() {
      if (values.get("query") == null) {
        throw new PiloterrSerializationException("The \"query\" parameter is required.", "query");
      }
      return new BookingCarSearchParams(java.util.Collections.unmodifiableMap(new LinkedHashMap<>(values)));
    }
  }
}
