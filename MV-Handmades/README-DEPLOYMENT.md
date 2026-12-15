# MV Handmades — rebuilt project

This bundle contains a GitHub Pages storefront, Firestore rules, and an optional Firebase Cloud Function for automatic WhatsApp order confirmations.

## Important: two operating modes

### A. Spark plan (no Cloud Function)
- GitHub Pages can host the static storefront.
- Firestore can store orders and products.
- The customer sees an on-screen order confirmation.
- The owner can receive orders in the Android manager.
- **Automatic outbound WhatsApp messages are not sent in this mode.**

### B. Automatic WhatsApp mode
Requires:
1. Firebase Blaze plan with a linked billing account. Cloud Functions deployment requires Blaze, even though Functions has a no-cost usage tier. Set budget alerts before enabling billing.
2. Meta WhatsApp Business Platform / Cloud API setup.
3. A WhatsApp Business phone number ID and access token.
4. An approved Utility template named `order_placed`, English, with exactly these body variables:
   - `{{1}}` customer name
   - `{{2}}` order ID
   - `{{3}}` order total
5. Explicit customer opt-in. The checkout form includes a required consent checkbox.

Suggested template body:
`Hello {{1}}! 🌸 Thank you for choosing MV Handmades. Your order #{{2}} has been placed successfully. Your total is ₹{{3}} and payment is Cash on Delivery. We are delighted to make something special for you. Thank you for supporting our handmade business! ❤️`

Meta may review or reject templates; use the exact approved template name and language in the function.

## 1. Configure Firebase web app

Open Firebase Console → Project settings → General → Your apps → add/select the Web app → SDK setup → Config.

In `index.html`, replace:
- `PASTE_API_KEY`
- `PASTE_AUTH_DOMAIN`
- `PASTE_PROJECT_ID`
- `PASTE_APP_ID`

These web app identifiers are not service-account secrets. Never put a service-account private key or admin SDK credential in `index.html`.

## 2. Create owner sign-in

Firebase Console → Authentication → Sign-in method → enable Email/Password.
Add the owner user in Authentication → Users.

Edit `firestore.rules` and replace:
- `REPLACE_WITH_OWNER_EMAIL_1`
- `REPLACE_WITH_OWNER_EMAIL_2`

Use the exact Firebase Authentication email addresses. If you only need one owner, use the same real owner email in the first slot and a second trusted owner email in the second slot, or adjust the list to one entry.

Publish the rules in Firebase Console or deploy with Firebase CLI.

## 3. Firestore

Create a Cloud Firestore database in production mode. Deploy `firestore.rules`.

Collections used:
- `shop/theme`
- `products/{productId}`
- `orders/{orderId}`

The checkout stores payment method as `cod`; the visible button label is simply **Place Order**.

## 4. GitHub Pages

Upload `index.html`, `logo.png` (your shop logo), and the Firebase files to the repository root. Enable GitHub Pages from repository Settings → Pages → Deploy from a branch → `main` → `/ (root)`.

The owner panel is available at:
`https://YOUR_USERNAME.github.io/YOUR_REPOSITORY/#admin`

The admin link is hidden from normal visitors, but this is not a security boundary. Firestore rules are the actual access control.

## 5. Automatic WhatsApp deployment (optional; Blaze + Meta required)

Install Firebase CLI and sign in:
```bash
npm install -g firebase-tools
firebase login
firebase use YOUR_FIREBASE_PROJECT_ID
```

From this project folder:
```bash
cd functions
npm install
cd ..
firebase functions:secrets:set WA_ACCESS_TOKEN
firebase functions:secrets:set WA_PHONE_NUMBER_ID
firebase deploy --only functions
```

Set the Graph API version parameter when prompted or the bundle defaults to Meta Graph API `v27.0` as of December 2026; verify the current version in Meta's changelog before deployment.

The function sends an approved `order_placed` template only when the customer checked the WhatsApp consent box. It records `whatsappStatus` as `sending`, `sent`, or `failed` on the order document.

## 6. Test before sharing the shop

1. Open the website and confirm products load.
2. Add one product to the cart.
3. Place a test order using your own number and address.
4. Check Firestore → `orders`.
5. If automatic WhatsApp is enabled, check `whatsappStatus` and the Meta delivery status.
6. Sign in at `/#admin`, edit a test product, save, and verify it updates publicly.

## Notes and limitations

- Firestore security rules restrict writes to shop/theme and products to the owner email allowlist.
- The customer must explicitly opt in to WhatsApp order messages.
- WhatsApp business-initiated messages are subject to Meta's template, consent, and messaging policies.
- The code stores compressed product images as data URLs in Firestore documents. Keep images reasonably small; Firestore documents have a 1 MiB size limit.
- The storefront's browser-side order submission is suitable for a small prototype. For stronger price integrity and anti-abuse protection, migrate order creation to a trusted callable backend that recalculates totals from server-side product records.
- The optional Android source from the previous project should be added to a complete Android Studio Gradle project and tested on both target devices before release. This ZIP does not claim to contain a built APK.
