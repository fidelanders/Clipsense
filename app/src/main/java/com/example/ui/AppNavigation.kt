package com.example.ui

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.credentials.CredentialManager
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.R
import com.example.ai.VideoIntelligenceService
import com.example.auth.authStateFlow
import com.example.auth.onGoogleSignInClicked
import com.example.auth.signOutUser
import com.example.data.FirestoreAnalysisStore
import com.example.data.LocalAnalysisStore
import com.example.data.VideoAnalysisRepository
import com.example.media.MediaCollector
import com.example.ui.screens.AnalysisDetailScreen
import com.example.ui.screens.StudioHomeScreen
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore

const val ROUTE_STUDIO = "studio"
const val ROUTE_DETAIL = "detail/{analysisId}"

@Composable
fun AppNavigation(auth: FirebaseAuth = Firebase.auth) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val credentialManager = remember { CredentialManager.create(context) }

    val currentUser by auth.authStateFlow()
        .collectAsStateWithLifecycle(initialValue = auth.currentUser)

    val user = currentUser
    val sessionKey = user?.uid ?: "local_test"

    key(sessionKey) {
        val viewModel: ClipSenseViewModel = viewModel(
            key = sessionKey,
            factory = viewModelFactory {
                initializer {
                    val app = checkNotNull(this[APPLICATION_KEY]) {
                        "APPLICATION_KEY missing from CreationExtras"
                    }
                    val store = if (user != null) {
                        val databaseId = app.getString(R.string.firestore_database_id)
                        val db = FirebaseFirestore.getInstance(databaseId)
                        FirestoreAnalysisStore(
                            repository = VideoAnalysisRepository(db, auth),
                            userId = user.uid
                        )
                    } else {
                        LocalAnalysisStore(app)
                    }
                    ClipSenseViewModel(
                        store = store,
                        mediaCollector = MediaCollector(app),
                        aiService = VideoIntelligenceService(),
                        currentUserId = sessionKey
                    )
                }
            }
        )

        ClipSenseNavHost(
            viewModel = viewModel,
            isSignedIn = user != null,
            userDisplayName = user?.displayName ?: user?.email ?: "Test Mode (Local)",
            onSignInClick = {
                onGoogleSignInClicked(
                    context = context,
                    credentialManager = credentialManager,
                    onAuthSuccess = {},
                    onAuthError = {},
                    scope = scope
                )
            },
            onSignOut = {
                signOutUser(credentialManager = credentialManager, scope = scope)
            }
        )
    }
}

@Composable
private fun ClipSenseNavHost(
    viewModel: ClipSenseViewModel,
    isSignedIn: Boolean,
    userDisplayName: String,
    onSignInClick: () -> Unit,
    onSignOut: () -> Unit
) {
    val navController = rememberNavController()

    NavHost(
        navController = navController,
        startDestination = ROUTE_STUDIO
    ) {
        composable(ROUTE_STUDIO) {
            StudioHomeScreen(
                viewModel = viewModel,
                isSignedIn = isSignedIn,
                userDisplayName = userDisplayName,
                onOpenAnalysis = { analysisId ->
                    navController.navigate("detail/${Uri.encode(analysisId)}")
                },
                onSignInClick = onSignInClick,
                onSignOut = onSignOut
            )
        }

        composable(
            route = ROUTE_DETAIL,
            arguments = listOf(navArgument("analysisId") { type = NavType.StringType })
        ) { backStackEntry ->
            val analysisId = backStackEntry.arguments?.getString("analysisId").orEmpty()
            AnalysisDetailScreen(
                analysisId = analysisId,
                viewModel = viewModel,
                onNavigateBack = { navController.popBackStack() }
            )
        }
    }
}
