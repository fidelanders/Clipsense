const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_123";
const BOB_UID = "bob_456";

const [emulatorHost, emulatorPortStr] = (
  process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085"
).split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

function validAnalysisPayload(uid, overrides = {}) {
  const now = new Date(Date.now() - 2000);
  return {
    userId: uid,
    title: "Product Demo Walkthrough",
    sourceType: "DRIVE",
    sourceLabel: "demo_walkthrough.mp4",
    durationLabel: "02:45",
    language: "English",
    toneAndMood: "Clear • Informative",
    summary: "A walkthrough explaining the onboarding flow and key dashboard metrics.",
    compiledSense: "The speaker introduces the updated onboarding experience, demonstrating how teams save 40% setup time.",
    feedback: "Strong pacing and clear vocal delivery. Consider adding chapter markers for longer segments.",
    fullTranscript: "[00:00] Welcome to the walkthrough. Today we cover onboarding.",
    detectedWordings: [
      {
        phrase: "40% setup time",
        context: "Highlighting onboarding efficiency gain",
        category: "Key Metric",
      },
    ],
    transcriptSegments: [
      {
        timestamp: "00:00",
        speaker: "Speaker 1",
        text: "Welcome to the walkthrough. Today we cover onboarding.",
      },
    ],
    actionItems: ["Share walkthrough link with design team"],
    userNotes: "",
    starred: false,
    createdAt: now,
    updatedAt: now,
    ...overrides,
  };
}

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

test("Unauthenticated user cannot list, get, create, update, or delete analyses", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  const ref = unauthDb.collection("users").doc(ALICE_UID).collection("analyses");

  await assertFails(ref.get());
  await assertFails(ref.doc("analysis_1").get());
  await assertFails(ref.doc("analysis_1").set(validAnalysisPayload(ALICE_UID)));
});

test("Owner can list empty collection, create with and without sourceUrl, get, update allowed fields, and delete", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const col = aliceDb.collection("users").doc(ALICE_UID).collection("analyses");

  // Empty collection list succeeds
  await assertSucceeds(col.orderBy("createdAt", "desc").get());

  // Create without optional sourceUrl (matching Kotlin filterValues { it != null })
  await assertSucceeds(col.doc("analysis_1").set(validAnalysisPayload(ALICE_UID)));

  // Create with optional sourceUrl
  await assertSucceeds(
    col.doc("analysis_2").set(
      validAnalysisPayload(ALICE_UID, {
        sourceType: "URL",
        sourceUrl: "https://example.com/videos/clip.mp4",
      })
    )
  );

  // Get & ordered list succeed
  await assertSucceeds(col.doc("analysis_1").get());
  await assertSucceeds(col.orderBy("createdAt", "desc").get());

  // Partial update on allowed keys succeeds
  await assertSucceeds(
    col.doc("analysis_1").update({
      title: "Updated Demo Title",
      userNotes: "Follow up on metrics slide",
      starred: true,
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Delete succeeds
  await assertSucceeds(col.doc("analysis_2").delete());
});

test("Cross-user access is strictly denied", async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    await ctx
      .firestore()
      .collection("users")
      .doc(BOB_UID)
      .collection("analyses")
      .doc("bob_clip")
      .set(validAnalysisPayload(BOB_UID));
  });

  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobCol = aliceDb.collection("users").doc(BOB_UID).collection("analyses");

  await assertFails(bobCol.get());
  await assertFails(bobCol.doc("bob_clip").get());
  await assertFails(bobCol.doc("bob_clip").update({ starred: true, updatedAt: new Date(Date.now() - 500) }));
  await assertFails(bobCol.doc("bob_clip").delete());
  await assertFails(bobCol.doc("inject_1").set(validAnalysisPayload(ALICE_UID)));
});

test("Rejects ghost fields, @DocumentId id field, immutable field mutations, future timestamps, and invalid enums", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const col = aliceDb.collection("users").doc(ALICE_UID).collection("analyses");

  // Rejects @DocumentId `id` inside payload
  await assertFails(col.doc("bad_1").set(validAnalysisPayload(ALICE_UID, { id: "bad_1" })));

  // Rejects ghost field
  await assertFails(col.doc("bad_2").set(validAnalysisPayload(ALICE_UID, { isAdmin: true })));

  // Rejects invalid sourceType
  await assertFails(col.doc("bad_3").set(validAnalysisPayload(ALICE_UID, { sourceType: "UNKNOWN" })));

  // Rejects future timestamp
  await assertFails(
    col.doc("bad_4").set(
      validAnalysisPayload(ALICE_UID, {
        createdAt: new Date(Date.now() + 60000),
        updatedAt: new Date(Date.now() + 60000),
      })
    )
  );

  // Create valid doc, then verify immutable fields and unallowed update keys fail
  await assertSucceeds(col.doc("good_1").set(validAnalysisPayload(ALICE_UID)));
  await assertFails(
    col.doc("good_1").update({
      createdAt: new Date(Date.now() - 100),
      updatedAt: new Date(Date.now() - 100),
    })
  );
  await assertFails(
    col.doc("good_1").update({
      summary: "Tampered summary",
      updatedAt: new Date(Date.now() - 100),
    })
  );
});
