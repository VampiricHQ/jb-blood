package blood;

import com.intellij.lang.Language;
import com.intellij.openapi.fileTypes.LanguageFileType;
import javax.swing.Icon;

public final class Blood extends LanguageFileType {
    static final Language LANGUAGE = new Language("Blood") {};
    public static final Blood INSTANCE = new Blood();

    private Blood() { super(LANGUAGE); }
    public String getName() { return "Blood"; }
    public String getDescription() { return "Blood source"; }
    public String getDefaultExtension() { return "blood"; }
    public Icon getIcon() { return com.intellij.icons.AllIcons.FileTypes.Text; }
}
