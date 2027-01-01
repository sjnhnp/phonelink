import SwiftUI

struct LoginView: View {
    @EnvironmentObject private var model: AppModel
    @State private var origin = ""
    @State private var username = ""
    @State private var password = ""
    @State private var busy = false
    @State private var error: String?

    private var canSubmit: Bool { !busy && !origin.isEmpty && !username.isEmpty && !password.isEmpty }

    var body: some View {
        Form {
            Section {
                TextField("服务端地址", text: $origin, prompt: Text(verbatim: "https://phonelink.example.com"))
                    .keyboardType(.URL)
                    .textContentType(.URL)
                    .accessibilityIdentifier("origin")
                TextField("用户名", text: $username)
                    .textContentType(.username)
                    .accessibilityIdentifier("username")
                SecureField("密码", text: $password)
                    .textContentType(.password)
                    .onSubmit(submit)
                    .accessibilityIdentifier("password")
            } header: {
                Text("登录 PhoneLink")
            } footer: {
                VStack(alignment: .leading, spacing: 6) {
                    Text("填写自建服务端地址与管理员账号。密码不会保存在本机；通话需要 HTTPS。")
                    if let message = error ?? model.loginNotice {
                        Text(message).foregroundColor(.red)
                    }
                }
            }
            Section {
                Button(action: submit) {
                    HStack {
                        Spacer()
                        if busy { ProgressView() } else { Text("登录并进入控制台") }
                        Spacer()
                    }
                }
                .disabled(!canSubmit)
                .accessibilityIdentifier("login")
            }
        }
        .textInputAutocapitalization(.never)
        .autocorrectionDisabled()
        .onAppear {
            origin = model.config.origin
            username = model.config.username
        }
    }

    private func submit() {
        guard canSubmit else { return }
        busy = true
        error = nil
        Task {
            do {
                try await model.login(origin: origin, username: username.trimmingCharacters(in: .whitespaces), password: password)
                password = ""
            } catch {
                self.error = error.localizedDescription
            }
            busy = false
        }
    }
}
