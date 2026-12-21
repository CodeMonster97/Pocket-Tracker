import { cert, getApps, initializeApp } from 'firebase-admin/app';
import { getMessaging } from 'firebase-admin/messaging';

/**
 * Thin wrapper around Firebase Admin SDK. FCM is used only to deliver signed
 * data messages. If no service account is configured the server still runs, and
 * lookups fail cleanly with PUSH_FAILED instead of crashing.
 */
export function createFcm(config) {
  const account = config.fcmServiceAccount;
  if (!account) {
    return {
      enabled: false,
      async send() {
        const err = new Error('FCM is not configured');
        err.code = 'messaging/fcm-disabled';
        throw err;
      },
    };
  }

  const app = getApps().length ? getApps()[0] : initializeApp({ credential: cert(account) });
  const messaging = getMessaging(app);

  return {
    enabled: true,
    send: (message) => messaging.send(message),
  };
}
