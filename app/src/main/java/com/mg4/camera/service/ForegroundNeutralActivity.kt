package com.mg4.camera.service

/**
 * 标记接口：**不参与「App 是否在前台」判定的 Activity**。
 *
 * 背景（v4.2 修复）：[ClusterKeepAliveActivity] 是挂在副屏上的透明保活占位页，
 * 它在 `startRecording()` 时被拉起、在 `stopRecording()` 时 finish。它虽然是 Activity，
 * 但对用户而言**不是本 App 的界面**——用户看到的仍是桌面/导航。
 *
 * 若把它计入 [AppForeground] 的前台计数，就会出现「录制中退到后台不显示悬浮图标、
 * 停止录制后反而显示」的倒置现象：
 * - 开始录制 → 占位页启动 → 计数 +1 → MainActivity 退到后台后计数仍为 1
 *   → `isForeground` 仍为 true → [FloatingCameraIcon.show] 直接返回 false，图标不出现；
 * - 停止录制 → 占位页 finish → 计数归零 → 图标才出现。
 *
 * 因此凡是「后台常驻/非用户界面」的 Activity 都应实现本接口，被前台判定忽略。
 */
interface ForegroundNeutralActivity
