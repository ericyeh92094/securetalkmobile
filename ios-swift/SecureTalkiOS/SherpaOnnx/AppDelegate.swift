//
//  AppDelegate.swift
//  SherpaOnnx
//
//  Created by fangjun on 2023/2/25.
//

import UIKit

@main
class AppDelegate: UIResponder, UIApplicationDelegate {



    func application(_ application: UIApplication, didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?) -> Bool {
        // Override point for customization after application launch.

        // Eagerly materialize the MK-21 USB microphone monitor so its
        // AVAudioSession observers (route-change / media-services-reset /
        // foreground / becomeActive) are installed *before* the OS posts
        // the first `.newDeviceAvailable` notification during launch.
        // Without this, the singleton is created lazily by whichever view
        // model touches it first, and the initial route-change event that
        // announces an already-attached USB microphone is missed — leaving
        // the cached `isMK21Attached` at `false` until an unrelated route
        // change refreshes it.
        _ = MK21MicrophoneMonitor.shared

        return true
    }

    // MARK: UISceneSession Lifecycle

    func application(_ application: UIApplication, configurationForConnecting connectingSceneSession: UISceneSession, options: UIScene.ConnectionOptions) -> UISceneConfiguration {
        // Called when a new scene session is being created.
        // Use this method to select a configuration to create the new scene with.
        return UISceneConfiguration(name: "Default Configuration", sessionRole: connectingSceneSession.role)
    }

    func application(_ application: UIApplication, didDiscardSceneSessions sceneSessions: Set<UISceneSession>) {
        // Called when the user discards a scene session.
        // If any sessions were discarded while the application was not running, this will be called shortly after application:didFinishLaunchingWithOptions.
        // Use this method to release any resources that were specific to the discarded scenes, as they will not return.
    }


}

