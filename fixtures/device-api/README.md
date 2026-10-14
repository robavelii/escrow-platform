# Device API test vectors

`canonical-requests.json` holds requests and the exact canonical text a device signs for each (DEVICE_API.md, "Signed requests"). The USSD Manager's `RequestSigner` and the backend's `DeviceRequests` are both tested against this file, so the two sides cannot drift apart.

Each vector has the request's `method`, `path` (with any query string), `timestamp`, `nonce` and `body` (UTF-8 text), and the `canonical` text expected. To add one, compute the canonical text by hand from DEVICE_API.md, not by running either implementation.
