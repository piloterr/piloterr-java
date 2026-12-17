package com.piloterr.params;

import com.piloterr.PiloterrParams;
import com.piloterr.PiloterrSerializationException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Parameters for {@code GET / POST /v2/booking/hotel/search}.
 *
 * <p>Generated from the Piloterr OpenAPI document. Do not edit by hand.
 */
public final class BookingHotelSearchParams implements PiloterrParams {
  private final Map<String, Object> values;

  private BookingHotelSearchParams(Map<String, Object> values) {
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

  /** Builder for {@link BookingHotelSearchParams}. */
  public static final class Builder {
    private final Map<String, Object> values = new LinkedHashMap<>();

    private Builder() {}

    /** Required. Required. City name such as Paris, or a Booking city or search URL. A hotel page URL belongs on hotel info. */
    public Builder query(String value) {
      values.put("query", value);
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

    /** Optional. YYYY-MM-DD. Send it only together with check_out, otherwise the API returns 400. */
    public Builder checkIn(String value) {
      values.put("check_in", value);
      return this;
    }

    /** Optional. YYYY-MM-DD. Required only when check_in is set, and it must be after check_in. */
    public Builder checkOut(String value) {
      values.put("check_out", value);
      return this;
    }

    /** Optional. Default 2. Default: 2. */
    public Builder adults(Number value) {
      values.put("adults", value);
      return this;
    }

    /** Optional. Default 0. Default: 0. */
    public Builder children(Number value) {
      values.put("children", value);
      return this;
    }

    /** Optional. One age per child. If children is set and this is empty, each child is 8. */
    public Builder childrenAges(String value) {
      values.put("children_ages", value);
      return this;
    }

    /** Optional. Default 1. Default: 1. */
    public Builder rooms(Number value) {
      values.put("rooms", value);
      return this;
    }

    /** Optional. Default en-gb. Unknown code returns 400. */
    public Builder language(String value) {
      values.put("language", value);
      return this;
    }

    /** Optional. Default USD. Must be 3 letters or the API returns 400. */
    public Builder currency(String value) {
      values.put("currency", value);
      return this;
    }

    /** Optional. Default 1. Default: 1. */
    public Builder page(Number value) {
      values.put("page", value);
      return this;
    }

    /** Optional. 0 to 10. */
    public Builder minScore(String value) {
      values.put("min_score", value);
      return this;
    }

    /** Optional. 1-5 or any. */
    public Builder stars(String value) {
      values.put("stars", value);
      return this;
    }

    /** Optional. hotels, apartments, hostels, villas, resorts, holiday homes. */
    public Builder propertyType(String value) {
      values.put("property_type", value);
      return this;
    }

    /** Optional. price, review_score, distance, class. */
    public Builder sortBy(String value) {
      values.put("sort_by", value);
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

    /** Validates required parameters and returns the immutable {@link BookingHotelSearchParams}. */
    public BookingHotelSearchParams build() {
      if (values.get("query") == null) {
        throw new PiloterrSerializationException("The \"query\" parameter is required.", "query");
      }
      return new BookingHotelSearchParams(java.util.Collections.unmodifiableMap(new LinkedHashMap<>(values)));
    }
  }
}
