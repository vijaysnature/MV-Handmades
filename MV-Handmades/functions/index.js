const { onDocumentCreated } = require("firebase-functions/v2/firestore");
const { defineSecret, defineString } = require("firebase-functions/params");
const { initializeApp } = require("firebase-admin/app");
const { getFirestore } = require("firebase-admin/firestore");

initializeApp();
const db = getFirestore();

const WA_ACCESS_TOKEN = defineSecret("WA_ACCESS_TOKEN");
const WA_PHONE_NUMBER_ID = defineSecret("WA_PHONE_NUMBER_ID");
const WA_GRAPH_API_VERSION = defineString("WA_GRAPH_API_VERSION", { default: "v27.0" });

exports.sendOrderWhatsAppConfirmation = onDocumentCreated(
  {
    document: "orders/{orderId}",
    region: "asia-south1",
    secrets: [WA_ACCESS_TOKEN, WA_PHONE_NUMBER_ID]
  },
  async (event) => {
    const order = event.data?.data();
    if (!order || order.whatsappConsent !== true) return;

    const ref = db.collection("orders").doc(event.params.orderId);

    // Basic idempotency guard: avoid sending twice if the event is retried.
    const claimed = await db.runTransaction(async (tx) => {
      const snap = await tx.get(ref);
      if (!snap.exists || snap.get("whatsappStatus")) return false;
      tx.update(ref, { whatsappStatus: "sending" });
      return true;
    });
    if (!claimed) return;

    try {
      let to = String(order.phone || "").replace(/\D/g, "");
      if (to.length === 10) to = "91" + to;
      if (to.length < 11 || to.length > 15) throw new Error("Invalid WhatsApp number");

      const apiVersion = WA_GRAPH_API_VERSION.value();
      const endpoint = `https://graph.facebook.com/${apiVersion}/${WA_PHONE_NUMBER_ID.value()}/messages`;
      const response = await fetch(endpoint, {
        method: "POST",
        headers: {
          Authorization: `Bearer ${WA_ACCESS_TOKEN.value()}`,
          "Content-Type": "application/json"
        },
        body: JSON.stringify({
          messaging_product: "whatsapp",
          recipient_type: "individual",
          to,
          type: "template",
          template: {
            name: "order_placed",
            language: { code: "en" },
            components: [{
              type: "body",
              parameters: [
                { type: "text", text: String(order.name || "Customer").slice(0, 60) },
                { type: "text", text: event.params.orderId.slice(0, 8).toUpperCase() },
                { type: "text", text: String(order.total ?? "0") }
              ]
            }]
          }
        })
      });

      const body = await response.json().catch(() => ({}));
      if (!response.ok) throw new Error(JSON.stringify(body));
      await ref.update({
        whatsappStatus: "sent",
        whatsappMessageId: body.messages?.[0]?.id || null,
        whatsappSentAt: new Date()
      });
    } catch (error) {
      console.error("WhatsApp confirmation failed:", error);
      await ref.update({
        whatsappStatus: "failed",
        whatsappError: String(error.message || error).slice(0, 900)
      });
    }
  }
);
