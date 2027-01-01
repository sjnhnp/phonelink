import AVFoundation
import UIKit

/// 循环播放静音，使 App 在后台不被挂起。与其他音频混播，不打断音乐，也不抢占网页通话。
@MainActor
final class KeepAliveAudio {
    private var player: AVAudioPlayer?
    private var wanted = false
    private var observers: [NSObjectProtocol] = []

    var isPlaying: Bool { player?.isPlaying ?? false }

    init() {
        let center = NotificationCenter.default
        observers.append(center.addObserver(forName: AVAudioSession.interruptionNotification, object: nil, queue: .main) { [weak self] note in
            let raw = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt
            guard raw == AVAudioSession.InterruptionType.ended.rawValue else { return }
            MainActor.assumeIsolated { self?.ensurePlaying() }
        })
        observers.append(center.addObserver(forName: AVAudioSession.mediaServicesWereResetNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated {
                self?.player = nil
                self?.ensurePlaying()
            }
        })
        observers.append(center.addObserver(forName: UIApplication.didBecomeActiveNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.ensurePlaying() }
        })
    }

    func start() {
        wanted = true
        ensurePlaying()
    }

    func stop() {
        wanted = false
        player?.stop()
        player = nil
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }

    func ensurePlaying() {
        guard wanted, !isPlaying else { return }
        do {
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.playback, mode: .default, options: [.mixWithOthers])
            try session.setActive(true)
            if player == nil {
                let created = try AVAudioPlayer(data: Self.silentWav)
                created.numberOfLoops = -1
                player = created
            }
            player?.play()
        } catch {
            NSLog("[phonelink] 静音保活启动失败: %@", String(describing: error))
        }
    }

    /// 10 秒 8 kHz 单声道 16 位静音 WAV。
    private static let silentWav: Data = {
        let rate: UInt32 = 8000
        let bytes = rate * 2 * 10
        var data = Data()
        func put<T: FixedWidthInteger>(_ value: T) { withUnsafeBytes(of: value.littleEndian) { data.append(contentsOf: $0) } }
        data.append(contentsOf: Array("RIFF".utf8)); put(36 + bytes)
        data.append(contentsOf: Array("WAVEfmt ".utf8)); put(UInt32(16))
        put(UInt16(1)); put(UInt16(1)); put(rate); put(rate * 2); put(UInt16(2)); put(UInt16(16))
        data.append(contentsOf: Array("data".utf8)); put(bytes)
        data.append(Data(count: Int(bytes)))
        return data
    }()
}
