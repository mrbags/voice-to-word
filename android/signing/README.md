# Signing the Android app

Android only installs an update over an existing app when both are signed with the same
key. GitHub builds the app on a fresh machine every time, so to keep that key the same it
has to be stored as a private **repository secret**. Keys are never stored in this repository.

**Without a key** (the default), each build is signed with a throwaway debug key. The app
installs and works, but to install a newer build you first uninstall the old one (Settings →
Apps → Voice-to-Word → Uninstall), which also deletes its downloaded speech models.

## Adding your own key (once)

1. On any computer with Java, create a key (choose your own password):

   ```
   keytool -genkeypair -keystore voicetoword.keystore -storetype PKCS12 -alias voicetoword \
     -keyalg RSA -keysize 3072 -validity 10950 -dname "CN=Voice-to-Word"
   ```

   Keep `voicetoword.keystore` and its password somewhere safe: if they are lost, future
   builds can't update the installed app.

2. Turn it into text: `base64 -w0 voicetoword.keystore` (on a Mac: `base64 -i voicetoword.keystore`).

3. On GitHub, open the repository's **Settings → Secrets and variables → Actions** and add:

   | Secret | Value |
   | --- | --- |
   | `ANDROID_KEYSTORE_BASE64` | the text from step 2 |
   | `ANDROID_KEYSTORE_PASSWORD` | the password you chose |
   | `ANDROID_KEY_ALIAS` | `voicetoword` |
   | `ANDROID_KEY_PASSWORD` | the password you chose |

From the next build on, every version installs as an update. Uninstall the debug-signed
app once before installing the first build signed with your key.
