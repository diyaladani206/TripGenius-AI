import { apiRequest } from "./api";

export function getWeather(city) {
  const trimmedCity = typeof city === "string" ? city.trim() : "";
  if (!trimmedCity) {
    return Promise.reject(new Error("City name is required."));
  }

  return apiRequest(`/api/weather?city=${encodeURIComponent(trimmedCity)}`);
}
