import SwiftUI
import Photos
import PhotosUI
import UniformTypeIdentifiers

// Shared Pro Dark Palette
enum AppTheme {
    static let bgDark = Color(red: 0.055, green: 0.063, blue: 0.082)
    static let surfaceDark = Color(red: 0.086, green: 0.106, blue: 0.141)
    static let surfaceElevated = Color(red: 0.118, green: 0.145, blue: 0.196)
    static let accentCyan = Color(red: 0.220, green: 0.741, blue: 0.973)
    static let accentIndigo = Color(red: 0.506, green: 0.549, blue: 0.973)
    static let liveEmerald = Color(red: 0.063, green: 0.725, blue: 0.506)
    static let maskRed = Color(red: 0.957, green: 0.247, blue: 0.369)
    static let textPrimary = Color(red: 0.973, green: 0.980, blue: 0.988)
    static let textSecondary = Color(red: 0.580, green: 0.639, blue: 0.722)
}

struct ContentRootView: View {
    @StateObject private var vm = EditorViewModel()

    var body: some View {
        ZStack {
            AppTheme.bgDark.ignoresSafeArea()

            if vm.media == nil {
                HomeView(vm: vm)
            } else {
                EditorView(vm: vm)
            }
        }
        .alert("提示", isPresented: Binding(
            get: { vm.errorMessage != nil },
            set: { if !$0 { vm.errorMessage = nil } }
        )) {
            Button("知道了", role: .cancel) { vm.errorMessage = nil }
        } message: {
            Text(vm.errorMessage ?? "")
        }
    }
}

struct HomeView: View {
    @ObservedObject var vm: EditorViewModel
    @State private var showSystemPhotoPicker = false
    @State private var showFileImporter = false

    private let columns = [
        GridItem(.flexible(), spacing: 8),
        GridItem(.flexible(), spacing: 8),
        GridItem(.flexible(), spacing: 8)
    ]

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                // Header
                HStack {
                    VStack(alignment: .leading, spacing: 4) {
                        Text("灵动去印")
                            .font(.system(size: 28, weight: .bold))
                            .foregroundColor(AppTheme.textPrimary)
                        Text("iOS 原生 Live 实况照片 & 动图无痕去水印")
                            .font(.system(size: 14))
                            .foregroundColor(AppTheme.textSecondary)
                    }
                    Spacer()
                    Text("PatchMatch HD")
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundColor(AppTheme.liveEmerald)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 6)
                        .background(AppTheme.liveEmerald.opacity(0.16))
                        .clipShape(RoundedRectangle(cornerRadius: 10))
                }

                // Format badges
                HStack(spacing: 8) {
                    formatPill("LIVE 原生实况", tint: AppTheme.liveEmerald)
                    formatPill("GIF 动图", tint: AppTheme.accentCyan)
                    formatPill("MOV/MP4", tint: AppTheme.accentIndigo)
                    formatPill("HEIC 原彩", tint: Color.orange)
                }

                // Primary Live Photo Scanner Card
                Button {
                    vm.scanDeviceLivePhotos()
                } label: {
                    HStack(spacing: 16) {
                        ZStack {
                            Circle()
                                .fill(AppTheme.liveEmerald.opacity(0.22))
                                .frame(width: 54, height: 54)
                            Image(systemName: "livephoto")
                                .font(.system(size: 26, weight: .semibold))
                                .foregroundColor(AppTheme.liveEmerald)
                        }
                        VStack(alignment: .leading, spacing: 5) {
                            HStack(spacing: 8) {
                                Text("一键扫描 iPhone 实况照片")
                                    .font(.system(size: 18, weight: .bold))
                                    .foregroundColor(AppTheme.textPrimary)
                                Text("推荐")
                                    .font(.system(size: 10, weight: .bold))
                                    .foregroundColor(.black)
                                    .padding(.horizontal, 6)
                                    .padding(.vertical, 2)
                                    .background(AppTheme.liveEmerald)
                                    .clipShape(RoundedRectangle(cornerRadius: 5))
                            }
                            Text("直读原相机 HEIC 原图 + QuickTime 动态视频，导出后系统相册依然长按播放实况")
                                .font(.system(size: 12))
                                .foregroundColor(AppTheme.textSecondary)
                                .multilineTextAlignment(.leading)
                        }
                        Spacer(minLength: 0)
                    }
                    .padding(20)
                    .background(
                        LinearGradient(
                            colors: [Color(red: 0.024, green: 0.306, blue: 0.231), Color(red: 0.059, green: 0.090, blue: 0.165)],
                            startPoint: .topLeading,
                            endPoint: .bottomTrailing
                        )
                    )
                    .overlay(
                        RoundedRectangle(cornerRadius: 22)
                            .stroke(AppTheme.liveEmerald.opacity(0.55), lineWidth: 1)
                    )
                    .clipShape(RoundedRectangle(cornerRadius: 22))
                }
                .disabled(vm.isLoadingMedia)

                // System Photo Picker Card
                Button {
                    Task {
                        _ = await AppleLivePhotoCodec.requestPhotoPermission()
                        showSystemPhotoPicker = true
                    }
                } label: {
                    VStack(spacing: 12) {
                        if vm.isLoadingMedia {
                            ProgressView()
                                .tint(AppTheme.accentCyan)
                                .scaleEffect(1.2)
                            Text("正在无损提取原图与动态轨道...")
                                .font(.system(size: 14))
                                .foregroundColor(AppTheme.textPrimary)
                        } else {
                            ZStack {
                                Circle()
                                    .fill(AppTheme.accentCyan.opacity(0.18))
                                    .frame(width: 52, height: 52)
                                Image(systemName: "photo.on.rectangle.angled")
                                    .font(.system(size: 24, weight: .semibold))
                                    .foregroundColor(AppTheme.accentCyan)
                            }
                            Text("从苹果相册选择 实况 / GIF / 视频")
                                .font(.system(size: 16, weight: .semibold))
                                .foregroundColor(AppTheme.textPrimary)
                            Text("自动识别 Live Photo、GIF 动图与高清短视频")
                                .font(.system(size: 12))
                                .foregroundColor(AppTheme.textSecondary)
                        }
                    }
                    .frame(maxWidth: .infinity)
                    .frame(height: 160)
                    .background(
                        LinearGradient(
                            colors: [Color(red: 0.09, green: 0.145, blue: 0.33), Color(red: 0.059, green: 0.090, blue: 0.165)],
                            startPoint: .topLeading,
                            endPoint: .bottomTrailing
                        )
                    )
                    .overlay(
                        RoundedRectangle(cornerRadius: 22)
                            .stroke(AppTheme.accentCyan.opacity(0.5), lineWidth: 1)
                    )
                    .clipShape(RoundedRectangle(cornerRadius: 22))
                }
                .disabled(vm.isLoadingMedia)

                // Files App Importer Row
                Button {
                    showFileImporter = true
                } label: {
                    HStack(spacing: 12) {
                        Image(systemName: "folder.badge.plus")
                            .font(.system(size: 20))
                            .foregroundColor(AppTheme.accentIndigo)
                        VStack(alignment: .leading, spacing: 2) {
                            Text("从「文件」App 导入 GIF / 视频")
                                .font(.system(size: 14, weight: .medium))
                                .foregroundColor(AppTheme.textPrimary)
                            Text("支持隔空投送、微信或浏览器保存到「文件」的动图与视频")
                                .font(.system(size: 11))
                                .foregroundColor(AppTheme.textSecondary)
                        }
                        Spacer()
                    }
                    .padding(14)
                    .background(AppTheme.surfaceDark)
                    .clipShape(RoundedRectangle(cornerRadius: 14))
                }
                .disabled(vm.isLoadingMedia)

                Text("核心能力")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundColor(AppTheme.textPrimary)
                    .padding(.top, 4)

                featureCard(
                    icon: "livephoto.play",
                    tint: AppTheme.liveEmerald,
                    title: "苹果原生实况 (HEIC + QuickTime MOV) 无损直出",
                    desc: "完整写入 Apple MakerNote [17] 与 QuickTime content.identifier / still-image-time 轨道，100% 原生相册实况体验。"
                )
                featureCard(
                    icon: "wand.and.stars",
                    tint: AppTheme.accentCyan,
                    title: "PatchMatch 环境纹理合成 + 智能消字",
                    desc: "自动克隆水印周围的真实环境纹理与噪点，并提供智能笔画分离，告别糊成一团的马赛克色块。"
                )
                featureCard(
                    icon: "lock.shield.fill",
                    tint: Color.orange,
                    title: "100% 离线本地运算",
                    desc: "不上传任何服务器、无需联网，直接在 iPhone A 系列芯片本地高速完成修复。"
                )
            }
            .padding(20)
        }
        .sheet(isPresented: $vm.showLivePhotoPicker) {
            NavigationStack {
                ZStack {
                    AppTheme.bgDark.ignoresSafeArea()
                    if vm.isScanningLivePhotos {
                        VStack(spacing: 12) {
                            ProgressView().tint(AppTheme.liveEmerald)
                            Text("正在读取相册中的实况照片...")
                                .font(.system(size: 14))
                                .foregroundColor(AppTheme.textSecondary)
                        }
                    } else if vm.scannedLivePhotos.isEmpty {
                        VStack(spacing: 10) {
                            Image(systemName: "livephoto.slash")
                                .font(.system(size: 38))
                                .foregroundColor(AppTheme.textSecondary)
                            Text("未找到实况照片")
                                .font(.system(size: 16, weight: .semibold))
                                .foregroundColor(AppTheme.textPrimary)
                            Text("请确认系统「设置 → 照片」中已允许访问所有照片")
                                .font(.system(size: 13))
                                .foregroundColor(AppTheme.textSecondary)
                        }
                        .padding(24)
                    } else {
                        ScrollView {
                            LazyVGrid(columns: columns, spacing: 8) {
                                ForEach(vm.scannedLivePhotos) { item in
                                    LivePhotoThumbCell(item: item) {
                                        vm.selectScannedLivePhoto(item)
                                    }
                                }
                            }
                            .padding(12)
                        }
                    }
                }
                .navigationTitle("实况照片 (\(vm.scannedLivePhotos.count))")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("关闭") { vm.showLivePhotoPicker = false }
                    }
                }
            }
            .preferredColorScheme(.dark)
        }
        .sheet(isPresented: $showSystemPhotoPicker) {
            SystemPhotoPickerRepresentable { result in
                showSystemPhotoPicker = false
                if let result {
                    vm.handlePHPickerResult(result)
                }
            }
            .ignoresSafeArea()
        }
        .fileImporter(
            isPresented: $showFileImporter,
            allowedContentTypes: [.gif, .movie, .mpeg4Movie, .image]
        ) { res in
            switch res {
            case .success(let url):
                vm.loadFileURL(url)
            case .failure(let err):
                vm.errorMessage = err.localizedDescription
            }
        }
    }

    private func formatPill(_ title: String, tint: Color) -> some View {
        Text(title)
            .font(.system(size: 11, weight: .medium))
            .foregroundColor(tint)
            .padding(.horizontal, 10)
            .padding(.vertical, 4)
            .background(tint.opacity(0.14))
            .overlay(Capsule().stroke(tint.opacity(0.35), lineWidth: 1))
            .clipShape(Capsule())
    }

    private func featureCard(icon: String, tint: Color, title: String, desc: String) -> some View {
        HStack(alignment: .top, spacing: 14) {
            ZStack {
                RoundedRectangle(cornerRadius: 12)
                    .fill(tint.opacity(0.15))
                    .frame(width: 40, height: 40)
                Image(systemName: icon)
                    .font(.system(size: 18, weight: .semibold))
                    .foregroundColor(tint)
            }
            VStack(alignment: .leading, spacing: 4) {
                Text(title)
                    .font(.system(size: 15, weight: .semibold))
                    .foregroundColor(AppTheme.textPrimary)
                Text(desc)
                    .font(.system(size: 13))
                    .foregroundColor(AppTheme.textSecondary)
                    .lineSpacing(2)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(16)
        .background(AppTheme.surfaceDark)
        .clipShape(RoundedRectangle(cornerRadius: 16))
    }
}

private struct LivePhotoThumbCell: View {
    let item: ScannedIOSLivePhoto
    let onTap: () -> Void
    @State private var thumbnail: UIImage?

    var body: some View {
        Button(action: onTap) {
            ZStack(alignment: .topLeading) {
                Rectangle()
                    .fill(AppTheme.surfaceElevated)
                    .aspectRatio(1, contentMode: .fit)
                    .overlay {
                        if let thumbnail {
                            Image(uiImage: thumbnail)
                                .resizable()
                                .scaledToFill()
                        }
                    }
                    .clipped()

                HStack(spacing: 3) {
                    Image(systemName: "livephoto")
                        .font(.system(size: 9, weight: .bold))
                    Text("LIVE")
                        .font(.system(size: 9, weight: .bold))
                }
                .foregroundColor(AppTheme.liveEmerald)
                .padding(.horizontal, 5)
                .padding(.vertical, 2)
                .background(Color.black.opacity(0.68))
                .clipShape(RoundedRectangle(cornerRadius: 5))
                .padding(5)
            }
            .clipShape(RoundedRectangle(cornerRadius: 10))
        }
        .task {
            let opts = PHImageRequestOptions()
            opts.deliveryMode = .opportunistic
            opts.isNetworkAccessAllowed = true
            PHImageManager.default().requestImage(
                for: item.asset,
                targetSize: CGSize(width: 260, height: 260),
                contentMode: .aspectFill,
                options: opts
            ) { img, _ in
                if let img {
                    self.thumbnail = img
                }
            }
        }
    }
}

struct SystemPhotoPickerRepresentable: UIViewControllerRepresentable {
    let onComplete: (PHPickerResult?) -> Void

    func makeUIViewController(context: Context) -> PHPickerViewController {
        var config = PHPickerConfiguration(photoLibrary: .shared())
        config.selectionLimit = 1
        config.filter = .any(of: [.livePhotos, .images, .videos])
        let picker = PHPickerViewController(configuration: config)
        picker.delegate = context.coordinator
        return picker
    }

    func updateUIViewController(_ uiViewController: PHPickerViewController, context: Context) {}

    func makeCoordinator() -> Coordinator {
        Coordinator(onComplete: onComplete)
    }

    final class Coordinator: NSObject, PHPickerViewControllerDelegate {
        let onComplete: (PHPickerResult?) -> Void
        init(onComplete: @escaping (PHPickerResult?) -> Void) {
            self.onComplete = onComplete
        }
        func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
            onComplete(results.first)
        }
    }
}
