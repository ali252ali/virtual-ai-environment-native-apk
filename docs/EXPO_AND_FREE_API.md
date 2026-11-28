# Expo and free AI API workflow

## Expo

The `openExternal` native plugin opens an HTTPS page in the device's external browser. The top-bar Expo button opens `https://expo.dev`. The agent tool `open_expo` can open either the Expo Dashboard or Expo Snack (`destination: "snack"`).

The current app is a Capacitor Android app, not an Expo React Native app. Expo Build can build native Android projects, but this workflow prepares the Capacitor Android project first, compiles the included llama.cpp engine, then uploads the prepared project to Expo Build.

The app can now dispatch `.github/workflows/build-expo-apk.yml` in the user's GitHub repository. The workflow links/creates an Expo project with `eas init`, builds an APK on Expo's cloud service, downloads the APK, and attaches it as a GitHub Actions artifact. The app confirms only that the workflow was triggered; the user must check GitHub Actions for the final build result.

One-time setup:
1. Upload this project to a GitHub repository and push the workflow on the `main` branch.
2. In GitHub repository Settings → Secrets and variables → Actions, add `EXPO_TOKEN` using an Expo access token from https://expo.dev/settings/access-tokens . Expo documents using `EXPO_TOKEN` for CI authentication.
3. Create a GitHub fine-grained token for this repository with Actions: write. Create it at https://github.com/settings/personal-access-tokens . Enter the repository as `owner/repository` and this token in the app settings. The app stores it encrypted with Android Keystore.
4. Press “Build Expo APK” in Settings, or ask the agent to use `build_expo_apk`.

The workflow builds the code committed in the repository. Files the agent creates only inside its private app workspace are not automatically committed or uploaded to GitHub, so they must be added to the repository before the workflow can build them. Never put API keys or tokens in source files.

For quick web deliverables, generate a self-contained HTML/CSS/JavaScript app and export the HTML file. For Expo projects, generate the requested source/config files and explain that they must be imported into Snack or a project workspace before build.

## Free AI API discovery

The `find_free_api` tool performs a web search for providers with free tiers or free quotas. It should:

1. Prefer official provider documentation and pricing pages.
2. State that free quotas and eligibility may change.
3. Provide the official signup and API-key page.
4. Never scrape, guess, or retrieve private API keys.
5. Let the user create their own key and add it in Settings. The existing Android Keystore storage is used for the API key.

A provider's free tier is not a promise of unlimited or permanent free usage.
