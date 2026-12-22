using System.Diagnostics;
using System.Text;

namespace ConvertServerInstaller;

internal static class Program
{
    [STAThread]
    private static void Main()
    {
        ApplicationConfiguration.Initialize();
        Application.Run(new MainForm());
    }
}

internal sealed class MainForm : Form
{
    private readonly TextBox _host = new() { Width = 260, PlaceholderText = "203.0.113.10" };
    private readonly TextBox _port = new() { Width = 70, Text = "22" };
    private readonly TextBox _user = new() { Width = 180, Text = "root" };
    private readonly TextBox _key = new() { Width = 360, PlaceholderText = "C:\\Users\\you\\.ssh\\id_ed25519" };
    private readonly TextBox _repo = new() { Width = 360, PlaceholderText = "Path to Convert repository checkout" };
    private readonly TextBox _domain = new() { Width = 260, PlaceholderText = "chat.example.com" };
    private readonly TextBox _email = new() { Width = 260, PlaceholderText = "admin@example.com" };
    private readonly TextBox _publicIp = new() { Width = 260, PlaceholderText = "203.0.113.10" };
    private readonly TextBox _adminPassword = new() { Width = 260, UseSystemPasswordChar = true };
    private readonly TextBox _log = new() { Multiline = true, ReadOnly = true, ScrollBars = ScrollBars.Both, Dock = DockStyle.Fill, Font = new Font("Consolas", 9) };
    private readonly Button _deploy = new() { Text = "Развернуть узел по SSH", AutoSize = true };
    private readonly Button _checkHost = new() { Text = "Показать ключ сервера", AutoSize = true };

    public MainForm()
    {
        Text = "Convert Server Installer";
        Width = 880; Height = 720; StartPosition = FormStartPosition.CenterScreen;
        var panel = new TableLayoutPanel { Dock = DockStyle.Top, AutoSize = true, ColumnCount = 2, Padding = new Padding(12) };
        void Row(string label, Control control)
        {
            panel.Controls.Add(new Label { Text = label, AutoSize = true, Anchor = AnchorStyles.Left });
            panel.Controls.Add(control);
        }
        Row("IP или домен VPS", _host);
        Row("SSH-порт", _port);
        Row("SSH-пользователь", _user);
        Row("SSH private key (без пароля)", _key);
        Row("Каталог репозитория Convert", _repo);
        Row("Домен сервера", _domain);
        Row("Email для Let's Encrypt / admin", _email);
        Row("Публичный IPv4", _publicIp);
        Row("Пароль администратора Convert", _adminPassword);
        var buttons = new FlowLayoutPanel { AutoSize = true };
        buttons.Controls.Add(_deploy); buttons.Controls.Add(_checkHost);
        panel.Controls.Add(buttons); panel.SetColumnSpan(buttons, 2);
        Controls.Add(_log); Controls.Add(panel);
        _deploy.Click += async (_, _) => await DeployAsync();
        _checkHost.Click += async (_, _) => await RunAsync("ssh-keyscan", $"-p {_port.Text} {_host.Text}", null);
    }

    private void Append(string text)
    {
        if (InvokeRequired) { BeginInvoke(() => Append(text)); return; }
        _log.AppendText(text + Environment.NewLine);
    }

    private static string Quote(string value) => "\"" + value.Replace("\"", "\\\"") + "\"";

    private async Task<int> RunAsync(string file, string args, string? workingDir)
    {
        Append($"> {file} {args}");
        var psi = new ProcessStartInfo(file, args)
        {
            RedirectStandardOutput = true, RedirectStandardError = true, UseShellExecute = false,
            CreateNoWindow = true, WorkingDirectory = workingDir ?? Environment.CurrentDirectory,
            StandardOutputEncoding = Encoding.UTF8, StandardErrorEncoding = Encoding.UTF8,
        };
        using var process = new Process { StartInfo = psi };
        process.OutputDataReceived += (_, e) => { if (e.Data != null) Append(e.Data); };
        process.ErrorDataReceived += (_, e) => { if (e.Data != null) Append(e.Data); };
        process.Start();
        process.BeginOutputReadLine();
        process.BeginErrorReadLine();
        await process.WaitForExitAsync();
        return process.ExitCode;
    }

    private async Task DeployAsync()
    {
        _deploy.Enabled = false;
        try
        {
            var host = _host.Text.Trim(); var port = _port.Text.Trim(); var user = _user.Text.Trim();
            var key = _key.Text.Trim(); var repo = _repo.Text.Trim(); var domain = _domain.Text.Trim();
            var email = _email.Text.Trim(); var ip = _publicIp.Text.Trim(); var pass = _adminPassword.Text;
            if (host == "" || user == "" || key == "" || repo == "" || domain == "" || email == "" || ip == "" || pass.Length < 10)
                throw new InvalidOperationException("Заполните все поля; пароль администратора не короче 10 символов.");
            if (!File.Exists(key)) throw new FileNotFoundException("SSH-ключ не найден", key);
            if (!Directory.Exists(Path.Combine(repo, "deployment"))) throw new DirectoryNotFoundException("В каталоге нет deployment/");
            var sshBase = $"-i {Quote(key)} -o StrictHostKeyChecking=accept-new -o ConnectTimeout=15 -p {port}";
            var remote = $"{user}@{host}";
            Append("1/3 Копирование deployment и installer на сервер...");
            if (await RunAsync("ssh", $"{sshBase} {remote} \"rm -rf /tmp/convert-deploy && mkdir -p /tmp/convert-deploy/deployment /tmp/convert-deploy/installer\"", null) != 0)
                throw new Exception("SSH-подключение не удалось (проверьте ключ, пользователя и host key fingerprint).");
            foreach (var dir in new[] { "deployment", "installer" })
            {
                if (await RunAsync("scp", $"-i {Quote(key)} -o StrictHostKeyChecking=accept-new -P {port} -r {Quote(Path.Combine(repo, dir) + "/.")} {remote}:/tmp/convert-deploy/{dir}/", null) != 0)
                    throw new Exception($"Не удалось скопировать {dir}");
            }
            Append("2/3 Загрузка .env (секреты не пишутся в лог)...");
            var envFile = Path.GetTempFileName();
            var env = new StringBuilder();
            env.AppendLine("DOMAIN=" + domain);
            env.AppendLine("ACME_EMAIL=" + email);
            env.AppendLine("ADMIN_EMAIL=" + email);
            env.AppendLine("ADMIN_PASSWORD=" + pass);
            env.AppendLine("PUBLIC_IP=" + ip);
            env.AppendLine("SUPERADMIN_USERNAME=");
            env.AppendLine("MESH_ENABLED=true");
            env.AppendLine("MESH_NAME=Convert Node");
            env.AppendLine("MESH_REGION=default");
            File.WriteAllText(envFile, env.ToString());
            try
            {
                if (await RunAsync("scp", $"-i {Quote(key)} -o StrictHostKeyChecking=accept-new -P {port} {Quote(envFile)} {remote}:/tmp/convert-deploy/deployment/.env", null) != 0)
                    throw new Exception("Не удалось загрузить .env");
            }
            finally { File.Delete(envFile); }
            Append("3/3 Запуск установщика (может занять 10-20 минут)...");
            var exit = await RunAsync("ssh", $"-i {Quote(key)} -o StrictHostKeyChecking=accept-new -o ServerAliveInterval=30 -p {port} {remote} \"chmod +x /tmp/convert-deploy/deployment/*.sh && sudo bash /tmp/convert-deploy/deployment/install.sh --non-interactive\"", null);
            if (exit != 0) throw new Exception($"Установщик завершился с кодом {exit}. См. лог выше.");
            Append($"Готово. Проверьте https://{domain}/api/v1/health и https://{domain}/api/v1/mesh/node");
        }
        catch (Exception ex) { Append("Ошибка: " + ex.Message); }
        finally { _deploy.Enabled = true; }
    }
}
