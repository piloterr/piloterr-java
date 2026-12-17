package com.piloterr.params;

import com.piloterr.PiloterrParams;
import com.piloterr.PiloterrSerializationException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Parameters for {@code GET / POST /v2/booking/flight/search}.
 *
 * <p>Generated from the Piloterr OpenAPI document. Do not edit by hand.
 */
public final class BookingFlightSearchParams implements PiloterrParams {
  private final Map<String, Object> values;

  private BookingFlightSearchParams(Map<String, Object> values) {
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

  /** Builder for {@link BookingFlightSearchParams}. */
  public static final class Builder {
    private final Map<String, Object> values = new LinkedHashMap<>();

    private Builder() {}

    /** Required. Required. IATA pair, or a Booking flights URL. The value sent is the code or the page URL, not an API URL. */
    public Builder query(String value) {
      values.put("query", value);
      return this;
    }

    /** Optional. YYYY-MM-DD. Omit it: the route page still returns fares. If both dates are set, return_date must be after depart. */
    public Builder depart(String value) {
      values.put("depart", value);
      return this;
    }

    /** Optional. YYYY-MM-DD. Omit it for the route fares or a one-way hint. Must be after depart when both are set. */
    public Builder returnDate(String value) {
      values.put("return_date", value);
      return this;
    }

    /** Optional. Default 1. Default: 1. */
    public Builder adults(Number value) {
      values.put("adults", value);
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

    /** Validates required parameters and returns the immutable {@link BookingFlightSearchParams}. */
    public BookingFlightSearchParams build() {
      if (values.get("query") == null) {
        throw new PiloterrSerializationException("The \"query\" parameter is required.", "query");
      }
      return new BookingFlightSearchParams(java.util.Collections.unmodifiableMap(new LinkedHashMap<>(values)));
    }
  }
}
