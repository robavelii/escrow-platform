rootProject.name = "escrow-backend"

// The Keycloak provider for customer phone sign-in (docs/IDENTITY.md). Built with the backend so the Keycloak test
// runs the realm with it.
include("keycloak-phone-otp")
project(":keycloak-phone-otp").projectDir = file("../identity/keycloak-phone-otp")
