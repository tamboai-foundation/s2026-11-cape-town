#include <assert.h>
#include <stdio.h>
#include <string.h>

/* Inverse l'alphabet puis avance de 3 lettres */
void proteger(char *texte) {
    for (int i = 0; texte[i] != '\0'; i++) {
        char c = texte[i];
        if (c >= 'A' && c <= 'Z')
            texte[i] = 'A' + (25 - (c - 'A') + 3) % 26;
        else if (c >= 'a' && c <= 'z')
            texte[i] = 'a' + (25 - (c - 'a') + 3) % 26;
    }
}

/* La méthode est son propre inverse */
void deproteger(char *texte) {
    proteger(texte);
}

int main(void) {
    char mot[] = "CHAT";
    proteger(mot);
    assert(strcmp(mot, "AVCJ") == 0);
    deproteger(mot);
    assert(strcmp(mot, "CHAT") == 0);

    char message[] = "Bonjour Team Cape Town !";
    proteger(message);
    deproteger(message);
    assert(strcmp(message, "Bonjour Team Cape Town !") == 0);

    /* Regle d'or : 26 lettres donnent 26 resultats differents */
    char alphabet[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    proteger(alphabet);
    for (int i = 0; i < 26; i++)
        for (int j = i + 1; j < 26; j++)
            assert(alphabet[i] != alphabet[j]);

    printf("Tous les tests passent\n");
    return 0;
}
