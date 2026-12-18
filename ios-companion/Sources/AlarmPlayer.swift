import Foundation
import AVFoundation
import AudioToolbox

/// Generates and loops a loud dual-tone siren WAV buffer in memory with continuous vibration
/// so Find My iPhone works reliably even in background.
final class AlarmPlayer: ObservableObject {
    static let shared = AlarmPlayer()

    @Published private(set) var isPlaying = false
    private var player: AVAudioPlayer?
    private var vibrationTimer: Timer?

    func startAlarm() {
        if isPlaying { return }
        do {
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.playback, mode: .default, options: [.duckOthers])
            try session.setActive(true)

            let wavData = generateSirenWav(durationSeconds: 1.2, sampleRate: 22050)
            let audioPlayer = try AVAudioPlayer(data: wavData)
            audioPlayer.numberOfLoops = -1
            audioPlayer.volume = 1.0
            audioPlayer.prepareToPlay()
            audioPlayer.play()
            self.player = audioPlayer

            DispatchQueue.main.async {
                self.isPlaying = true
                AudioServicesPlaySystemSound(kSystemSoundID_Vibrate)
                self.vibrationTimer?.invalidate()
                self.vibrationTimer = Timer.scheduledTimer(withTimeInterval: 1.2, repeats: true) { _ in
                    AudioServicesPlaySystemSound(kSystemSoundID_Vibrate)
                }
            }
        } catch {
            print("AlarmPlayer error: \(error)")
        }
    }

    func stopAlarm() {
        player?.stop()
        player = nil
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
        DispatchQueue.main.async {
            self.vibrationTimer?.invalidate()
            self.vibrationTimer = nil
            self.isPlaying = false
        }
    }

    private func generateSirenWav(durationSeconds: Double, sampleRate: Int) -> Data {
        let numSamples = Int(durationSeconds * Double(sampleRate))
        var pcm = [Int16](repeating: 0, count: numSamples)
        for i in 0..<numSamples {
            let t = Double(i) / Double(sampleRate)
            // Alternating urgent 1800 Hz / 2400 Hz alarm tone
            let freq = (Int(t * 4) % 2 == 0) ? 1800.0 : 2400.0
            let sample = sin(2.0 * Double.pi * freq * t)
            pcm[i] = Int16(sample * 30000.0)
        }

        let dataSize = UInt32(numSamples * 2)
        let chunkSize = 36 + dataSize
        var data = Data()
        data.append("RIFF".data(using: .ascii)!)
        data.append(littleEndianBytes(chunkSize))
        data.append("WAVE".data(using: .ascii)!)
        data.append("fmt ".data(using: .ascii)!)
        data.append(littleEndianBytes(UInt32(16)))
        data.append(littleEndianBytes(UInt16(1))) // PCM
        data.append(littleEndianBytes(UInt16(1))) // Mono
        data.append(littleEndianBytes(UInt32(sampleRate)))
        data.append(littleEndianBytes(UInt32(sampleRate * 2)))
        data.append(littleEndianBytes(UInt16(2)))
        data.append(littleEndianBytes(UInt16(16)))
        data.append("data".data(using: .ascii)!)
        data.append(littleEndianBytes(dataSize))
        pcm.withUnsafeBytes { rawBuf in
            data.append(contentsOf: rawBuf)
        }
        return data
    }

    private func littleEndianBytes<T: FixedWidthInteger>(_ value: T) -> Data {
        var le = value.littleEndian
        return Data(bytes: &le, count: MemoryLayout<T>.size)
    }
}
